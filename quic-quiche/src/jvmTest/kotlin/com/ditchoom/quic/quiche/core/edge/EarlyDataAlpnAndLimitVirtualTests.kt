package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.writeFully
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicRefusedException
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.session.QuicEarlyDataOutcome
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketKeys
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The application protocols a 0-RTT client offers, and the first flight it holds while the early-data block runs: a
 * client sending early data offers only the protocol of the session it resumes, and is refused before it resolves a name
 * or a route when its options do not list it; a block opening past the stream limit its ticket remembers releases the
 * held flight, so the open that waits for the peer's credit completes.
 */
class EarlyDataAlpnAndLimitVirtualTests {
    private fun options(
        alpn: List<ApplicationProtocol> = listOf(PROTOCOL),
        bidirectional: Long = 100,
    ) = QuicClientOptions.Default
        .withApplicationProtocols(alpn)
        .withCertificateCheck(QuicCertificateCheck.Skipped)
        .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
        .withPmtuDiscovery(PmtuDiscovery.Off)
        .withSessionStore(QuicSessionStore.NotKept)
        .withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(bidirectional.toUInt())))

    private val tls = coreTlsConfig().withSessionTicketKeys(QuicSessionTicketKeys.Shared(keyMaterial()))

    @Test
    fun aClientNamingTwoProtocolsOffersOnlyTheSessionsWhenItSendsEarlyData() {
        val ticket = ticketFrom(options())
        VirtualPair.with(options(alpn = listOf(OTHER_PROTOCOL)), tls = tls, serverOptions = {
            it.withEarlyDataRule(EarlyDataRule.Accepted)
        }) { pair ->
            // Control: without early data the client offers both, and the handshake negotiates the server's.
            val control = pair.reconnect(options(alpn = listOf(PROTOCOL, OTHER_PROTOCOL)).withResumption(QuicResumption.Resume(ticket)))
            pair.runUntil { control.connection.state.value is ConnectionPhase.Established }
            assertEquals(OTHER_PROTOCOL, control.connection.applicationProtocol, "a client offering both negotiates this server's")

            val resumption =
                QuicResumption.ResumeWithEarlyData(
                    ticket,
                ) {
                    open()
                        .orFail()
                        .send.seam
                        .write(text(REQUEST), policy = Deadline.Within(1.hours))
                }
            val client = pair.reconnect(options(alpn = listOf(PROTOCOL, OTHER_PROTOCOL)).withResumption(resumption))
            launch { runCatching { client.connection.runEarlyData(resumption, client.offer) { client.connection.established() } } }
            pair.runUntil { client.connection.end() is EdgeEnd.Ended }
            val ended = assertIs<EdgeEnd.Ended>(client.connection.end())
            assertIs<ConnEnd.ByPeerTransport>(
                ended.end,
                "the offer was the session's protocol alone, so a server speaking another closes the handshake over it; " +
                    "an offer of both would reach a completed handshake whose early data is rejected instead",
            )
        }
    }

    @Test
    fun earlyDataForAProtocolTheOptionsDoNotListIsAnsweredRefusedBeforeAnyNameIsResolved() {
        val ticket = ticketFrom(options())
        val namesAsked = AtomicInteger()
        val unlisted = options(alpn = listOf(OTHER_PROTOCOL)).withResumption(QuicResumption.ResumeWithEarlyData(ticket) { })
        val resolver =
            HostResolver {
                namesAsked.incrementAndGet()
                Resolution.NoAddress(it)
            }
        val connect =
            recordedBlocking {
                connectQuicOnCore(
                    Dial("localhost", 9),
                    unlisted,
                    TransportConfig.Default.leaked().withNameResolution(NameResolution.Via(resolver)),
                    2.seconds,
                )
            }
        val refused = assertIs<QuicConnect.Refused>(connect, "a connect whose options cannot be honoured is answered refused")
        assertEquals(QuicRefusal.Option.EarlyData.ProtocolNotOffered(PROTOCOL, listOf(OTHER_PROTOCOL)), refused.refusal)
        assertEquals(0, namesAsked.get(), "nothing was resolved or opened")
    }

    @Test
    fun earlyDataForAProtocolTheOptionsDoNotListFailsBeforeAnyRouteIsAsked() {
        val ticket = ticketFrom(options())
        val routesAsked = AtomicInteger()
        val refused =
            recordedBlocking {
                assertFailsWith<QuicRefusedException> {
                    coreConnect(
                        mismatch = MismatchResponse.Fail,
                        host = Host("127.0.0.1"),
                        port = 9,
                        identity = Host("localhost"),
                        options =
                            options(alpn = listOf(OTHER_PROTOCOL)).withResumption(QuicResumption.ResumeWithEarlyData(ticket) { }),
                        factory = leakedMemory(),
                        api = platformQuicheApi(),
                        deadline = ConnectDeadline.after(2.seconds, realClock.clocks),
                        readPolicy = Deadline.Within(2.seconds),
                        writePolicy = Deadline.Within(2.seconds),
                        routeSource = {
                            routesAsked.incrementAndGet()
                            it.routeSourceAddress()
                        },
                        loops = realClock.loops,
                    )
                }
            }
        assertEquals(
            QuicRefusal.Option.EarlyData.ProtocolNotOffered(PROTOCOL, listOf(OTHER_PROTOCOL)),
            refused.refusal,
            "the refusal names the session's protocol and what the options list",
        )
        assertEquals(0, routesAsked.get(), "nothing was resolved or opened")
    }

    @Test
    fun anEarlyDataBlockOpeningPastTheRememberedStreamLimitReleasesTheFlightAndEveryOpenCompletes() {
        val ticket = ticketFrom(options(bidirectional = LIMIT))
        VirtualPair.with(
            options(bidirectional = LIMIT),
            tls = tls,
            serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) },
        ) { pair ->
            pair.accept()
            val serving = serve(pair)
            val opened = ArrayList<QuicStream>()
            val resumption =
                QuicResumption.ResumeWithEarlyData(ticket) {
                    // One more than the ticket remembers: the last open waits for credit the peer grants only after
                    // hearing from us, so it must release the held first flight.
                    repeat(LIMIT.toInt() + 1) { index ->
                        val stream = open().orFail()
                        stream.send.sendAndFinish(text("$REQUEST-$index"), 1.hours)
                        opened += stream
                    }
                }
            val client = pair.reconnect(options(bidirectional = LIMIT).withResumption(resumption))
            val replies = ArrayList<String>()
            launch {
                client.connection.runEarlyData(resumption, client.offer) { client.connection.established() }
                opened.forEach { replies += it.receive.readText(1.hours) }
            }
            pair.runUntil(within = 10.seconds) { replies.size == LIMIT.toInt() + 1 }
            assertEquals(List(LIMIT.toInt() + 1) { "ack:$REQUEST-$it" }, replies, "every open completed its exchange")
            assertEquals(
                QuicResumptionOutcome.Resumed(QuicEarlyDataOutcome.Accepted),
                client.connection.resumption,
            )
            serving.cancel()
        }
    }

    private fun CoroutineScope.serve(pair: VirtualPair): Job =
        launch {
            while (true) {
                val connection = pair.server.accept()
                launch {
                    while (true) {
                        val stream =
                            try {
                                connection.acceptStream()
                            } catch (ended: QuicCloseException) {
                                return@launch
                            }
                        stream.markReplaySafe()
                        val got = stream.readText()
                        stream.writeFully(text("ack:$got"), 1.hours)
                        stream.finishWriting()
                    }
                }
            }
        }

    private suspend fun QuicByteStream.readText(): String {
        val out = StringBuilder()
        while (true) {
            when (val chunk = read(1.hours) { it.readText(it.remaining()) }) {
                is ScopedReadResult.Data -> out.append(chunk.value)
                ScopedReadResult.End, ScopedReadResult.Reset -> return out.toString()
            }
        }
    }

    private fun ticketFrom(issuing: QuicClientOptions): QuicSessionTicket {
        var issued: QuicSessionTicket? = null
        VirtualPair.with(issuing, tls = tls, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            pair.runUntil { pair.client.connection.sessionTicket.value is QuicSessionTicketState.Issued }
            issued = assertIs<QuicSessionTicketState.Issued>(pair.client.connection.sessionTicket.value).ticket
        }
        return checkNotNull(issued)
    }

    private fun text(payload: String): ReadBuffer {
        val out = BufferFactory.Default.allocate(payload.length.bytes)
        out.writeText(payload)
        out.resetForRead()
        return out
    }

    private fun keyMaterial(): ReadBuffer {
        val key = BufferFactory.managed().allocate(QuicSessionTicketKeys.Shared.KEY_BYTES.bytes)
        repeat(QuicSessionTicketKeys.Shared.KEY_BYTES) { key.writeByte((it * 7 + 3).toByte()) }
        key.resetForRead()
        return key
    }

    private companion object {
        val PROTOCOL = ApplicationProtocol("resume-test")
        val OTHER_PROTOCOL = ApplicationProtocol("other-proto")
        const val REQUEST = "early-hello"

        /** The server's initial_max_streams_bidi, which the ticket remembers. */
        const val LIMIT = 2L
    }
}
