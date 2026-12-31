package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.writeFully
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.quiche.ByteStreamOrigin
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.conn.HandshakeFate
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.session.QuicEarlyDataChange
import com.ditchoom.quic.session.QuicEarlyDataOutcome
import com.ditchoom.quic.session.QuicEarlyDataRejection
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketKeys
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A server that rejects a client's 0-RTT (RFC 9001 §4.6.2) never sees it, and quiche keeps none of it: the core replays
 * the bytes the early-data block wrote on fresh 1-RTT streams when the server kept what they relied on, and ends the
 * connection with [QuicConnectionEnd.Refused.EarlyData] when it did not. The block runs once either way.
 */
class EarlyDataReplayVirtualTests {
    private fun options(uni: Long = 100) =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withSessionStore(QuicSessionStore.NotKept)
            .withIncomingStreams(IncomingStreams.Accept(unidirectional = QuicStreamLimit(uni.toUInt())))

    private val tls = platformTlsConfig().withSessionTicketKeys(QuicSessionTicketKeys.Shared(keyMaterial()))

    @Test
    fun aRejectedZeroRttIsReplayedOnceInOneRttWhenTheServerKeptWhatItReliedOn() {
        val ticket = ticketFrom(options())
        var runs = 0
        VirtualPair.with(options(), tls = tls) { pair ->
            pair.accept()
            val serving = serve(pair)
            var early: QuicStream? = null
            val resumption =
                QuicResumption.ResumeWithEarlyData(ticket) {
                    runs++
                    val stream = open().orFail()
                    stream.send.sendAndFinish(text(REQUEST), 1.hours)
                    early = stream
                }
            val client = pair.reconnect(options().withResumption(resumption))
            var reply = ""
            launch {
                client.connection.runEarlyData(resumption, client.offer) { client.connection.established() }
                reply = checkNotNull(early).receive.readText(1.hours)
            }
            pair.runUntil { reply.isNotEmpty() }
            pair.runFor(pair.oneWay * 6)
            assertEquals(
                QuicResumptionOutcome.Resumed(QuicEarlyDataOutcome.NotAccepted(QuicEarlyDataRejection.DeclinedByPeer)),
                client.connection.resumption,
            )
            assertEquals(listOf(Read(REQUEST, ByteStreamOrigin.Confirmed)), serving.read, "the bytes arrived once, in 1-RTT")
            assertEquals("ack:$REQUEST", reply, "the server answered on the stream the block opened")
            assertEquals(1, runs, "the block ran once")
            var read: QuicStatsRead = QuicStatsRead.Ended
            launch { read = client.connection.stats() }
            pair.runUntil { read is QuicStatsRead.Read }
            val stats = assertIs<QuicStatsRead.Read>(read).stats
            assertEquals(0L, stats.packetsLost, "quiche declared no rejected 0-RTT packet lost")
            assertEquals(0L, stats.streamBytesRetransmitted, "quiche re-sent none of the rejected 0-RTT")
            serving.job.cancel()
        }
    }

    @Test
    fun aRejectedZeroRttWithinTheServersLowerStreamLimitsIsReplayed() {
        val ticket = ticketFrom(options(uni = 100))
        VirtualPair.with(options(uni = 1), tls = tls, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            pair.accept()
            val serving = serve(pair, uni = true)
            val resumption = uniStreams(ticket, count = 1)
            val client = pair.reconnect(options(uni = 1).withResumption(resumption))
            launch { client.connection.runEarlyData(resumption, client.offer) { client.connection.established() } }
            pair.runUntil { serving.read.isNotEmpty() }
            pair.runFor(pair.oneWay * 6)
            assertIs<QuicEarlyDataOutcome.NotAccepted>(assertIs<QuicResumptionOutcome.Resumed>(client.connection.resumption).earlyData)
            assertEquals(listOf(Read(REQUEST, ByteStreamOrigin.Confirmed)), serving.read)
            assertIs<EdgeEnd.Open>(client.connection.end())
            serving.job.cancel()
        }
    }

    @Test
    fun aRejectedZeroRttOnMoreStreamsThanTheServerNowGrantsEndsTheConnectionUnsent() {
        val ticket = ticketFrom(options(uni = 100))
        VirtualPair.with(options(uni = 1), tls = tls, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            pair.accept()
            val serving = serve(pair, uni = true)
            var runs = 0
            val resumption = uniStreams(ticket, count = 2) { runs++ }
            val client = pair.reconnect(options(uni = 1).withResumption(resumption))
            var failed: Throwable? = null
            launch {
                failed =
                    runCatching {
                        client.connection.runEarlyData(
                            resumption,
                            client.offer,
                        ) { client.connection.established() }
                    }.exceptionOrNull()
            }
            pair.runUntil { client.connection.end() is EdgeEnd.Ended && failed != null }
            pair.runFor(pair.oneWay * 6)
            val expected =
                QuicConnectionEnd.Refused.EarlyData(
                    QuicEarlyDataRejection.DeclinedByPeer,
                    QuicEarlyDataChange.UnidirectionalStreams(remembered = 100, granted = 1, opened = 2),
                )
            assertEquals(expected, assertIs<QuicCloseException>(failed).end)
            val ended = assertIs<EdgeEnd.Ended>(client.connection.end())
            assertIs<HandshakeFate.NotCompleted>(
                ended.handshake,
                "a refused replay ends the connection before its completion counts: the connect fails",
            )
            assertEquals(emptyList(), serving.read, "no early byte reached the server")
            assertEquals(1, runs, "the block ran once")
            serving.job.cancel()
        }
    }

    /** An early-data block that writes [REQUEST] on each of [count] unidirectional streams, after [also]. */
    private fun uniStreams(
        ticket: QuicSessionTicket,
        count: Int,
        also: () -> Unit = {},
    ) = QuicResumption.ResumeWithEarlyData(ticket) {
        also()
        repeat(count) {
            openUni().orFail().sendAndFinish(text(REQUEST), 1.hours)
        }
    }

    /** The socket goes while the 0-RTT flight is out: the handshake is unconfirmed, so no other socket may carry it, and it ends at once. */
    @Test
    fun aSocketLostWithZeroRttInFlightEndsTheConnection() {
        val ticket = ticketFrom(options())
        VirtualPair.with(options(), tls = tls, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            val resumption =
                QuicResumption.ResumeWithEarlyData(ticket) {
                    val stream = open().orFail()
                    stream.send.sendAndFinish(text(REQUEST), 1.hours)
                }
            val client = pair.reconnect(options().withResumption(resumption))
            launch { runCatching { client.connection.runEarlyData(resumption, client.offer) { client.connection.established() } } }
            pair.runFor(1.milliseconds)
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = 1.seconds) { client.connection.end() is EdgeEnd.Ended }
            assertIs<ConnEnd.SocketFailed>(assertIs<EdgeEnd.Ended>(client.connection.end()).end)
            assertEquals(0, pair.opensAsked)
        }
    }

    /** A ticket from a server with [issuing] options and the shared keys. */
    private fun ticketFrom(issuing: QuicClientOptions): QuicSessionTicket {
        var issued: QuicSessionTicket? = null
        VirtualPair.with(issuing, tls = tls, serverOptions = { it.withEarlyDataRule(EarlyDataRule.Accepted) }) { pair ->
            pair.runUntil { pair.client.connection.sessionTicket.value is QuicSessionTicketState.Issued }
            issued = assertIs<QuicSessionTicketState.Issued>(pair.client.connection.sessionTicket.value).ticket
        }
        return checkNotNull(issued)
    }

    private data class Read(
        val text: String,
        val origin: ByteStreamOrigin,
    )

    private class Serving(
        val job: Job,
        val read: MutableList<Read>,
    )

    /** What every connection the server offers next receives on its streams; a bidirectional one is answered. */
    private fun CoroutineScope.serve(
        pair: VirtualPair,
        uni: Boolean = false,
    ): Serving {
        val read = ArrayList<Read>()
        val job =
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
                            val origin = stream.origin
                            stream.markReplaySafe()
                            val got = stream.readText()
                            read += Read(got, origin)
                            if (!uni) {
                                stream.writeFully(text("ack:$got"), 1.hours)
                                stream.finishWriting()
                            }
                        }
                    }
                }
            }
        return Serving(job, read)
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

    private fun text(payload: String): ReadBuffer {
        val out = BufferFactory.deterministic().allocate(payload.length.bytes)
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
        const val REQUEST = "early-hello"
    }
}
