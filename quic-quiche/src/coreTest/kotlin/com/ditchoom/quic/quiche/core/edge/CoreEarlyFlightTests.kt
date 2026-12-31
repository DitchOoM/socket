package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.ByteStreamOrigin
import com.ditchoom.quic.quiche.HandshakeHoldApi
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.demux.loopbackV4
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.readEach
import com.ditchoom.quic.session.QuicEarlyDataOutcome
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * What a client's 0-RTT block writes travels in its first flight as 0-RTT, all of it the congestion window lets go: the
 * first flight is not paced past the handshake's completion, which would turn the early data into 1-RTT data.
 *
 * The server's quiche drops the client's Handshake packets ([HandshakeHoldApi]) until every stream has arrived, so its
 * handshake cannot complete in the serve that reads the last 0-RTT datagrams, however late those are read. quiche keeps
 * a server's 1-RTT packets until its handshake completes, so a request the client sent as 1-RTT never arrives while held.
 */
class CoreEarlyFlightTests {
    @Test
    fun everyStreamTheEarlyBlockWritesArrivesAsEarlyData() =
        recordedBlocking {
            val hold = HandshakeHoldApi(platformQuicheApi())
            val serverOptions = options.forServer().withEarlyDataRule(EarlyDataRule.Accepted)
            val listener =
                CoreListener(
                    coreServe(
                        bind = loopbackV4(),
                        tls = platformTlsConfig(),
                        options = serverOptions,
                        factory = leakedMemory(),
                        api = hold,
                        readPolicy = TransportConfig.Default.readPolicy,
                        writePolicy = TransportConfig.Default.writePolicy,
                        stack = testNetStack,
                        config = ServerConfig(clocks = realClock.clocks),
                        clock = realClock,
                    ),
                    Serves.Early,
                )
            val origins = Channel<ByteStreamOrigin>(Channel.UNLIMITED)
            val serving =
                launch {
                    listener.serve {
                        val connection = this
                        connection.acceptReplaySafe { stream, origin ->
                            origins.send(origin)
                            stream.receive.seam.readEach { }
                        }
                    }
                }
            try {
                val peer = candidatesDial(listOf(SocketAddress(IpAddress(LOOPBACK), Port(listener.port.number))), "localhost")
                val cache = FirstTicket()
                connectQuicOnCore(
                    peer,
                    options.withSessionStore(QuicSessionStore.Supplied(cache)),
                    TransportConfig.Default.leaked(),
                    WAIT,
                ) {
                    withTimeout(WAIT) { cache.issued.await() }
                }.getOrElse { throw AssertionError("first connect: $it") }

                hold.holdHandshakes()
                val early =
                    QuicResumption.ResumeWithEarlyData(withTimeout(WAIT) { cache.issued.await() }) {
                        repeat(STREAMS) { i ->
                            val stream = open().orFail()
                            val request = bufferFactory.allocate(REQUEST.bytes)
                            request.writeText("$i:".padEnd(REQUEST, 'x'))
                            request.resetForRead()
                            stream.send.sendAndFinish(request, WAIT)
                            request.freeNativeMemory()
                        }
                    }
                val resumed =
                    connectQuicOnCore(peer, options.withResumption(early), TransportConfig.Default.leaked(), WAIT) { connection ->
                        val seen = ArrayList<ByteStreamOrigin>(STREAMS)
                        withTimeoutOrNull(WAIT) { repeat(STREAMS) { seen += origins.receive() } }
                        assertTrue(hold.holding, "the server's handshake was held while the streams arrived")
                        hold.release()
                        val waited = STREAMS - seen.size
                        assertEquals(0, waited, "$waited of $STREAMS streams the 0-RTT block wrote waited for the handshake")
                        val late = seen.count { it !is ByteStreamOrigin.Early }
                        assertEquals(0, late, "$late of $STREAMS streams the 0-RTT block wrote arrived after the handshake: $seen")
                        connection.handshake.resumption
                    }
                assertEquals<QuicResumptionOutcome>(
                    QuicResumptionOutcome.Resumed(QuicEarlyDataOutcome.Accepted),
                    assertIs<QuicConnect.Connected<QuicResumptionOutcome>>(resumed, "$resumed").value,
                )
            } finally {
                hold.release()
                serving.cancel()
                listener.closeAll()
            }
        }

    /** Hands the first ticket a server issues to [issued]. */
    private class FirstTicket : QuicSessionCache {
        val issued = CompletableDeferred<QuicSessionTicket>()

        override suspend fun take(server: QuicSessionKey): QuicSessionTicketState = QuicSessionTicketState.NotIssued

        override suspend fun keep(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) {
            issued.complete(ticket)
        }

        override suspend fun restore(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) = Unit
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"

        /**
         * Requests of a stream each, as many and as long as the interop runner's zerortt writes them: with the Initial
         * beside them, more than ten datagrams of 1200 bytes and less than the twelve a first flight's window carries.
         */
        const val STREAMS = 39
        const val REQUEST = 300
        val WAIT = 10.seconds
        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
                .withSessionStore(QuicSessionStore.NotKept)
    }
}
