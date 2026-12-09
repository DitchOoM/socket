package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.HandshakeHoldApi
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.PeerVerification
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicResumptionOutcome
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.QuicStreamOrigin
import com.ditchoom.socket.quic.ServerEarlyData
import com.ditchoom.socket.quic.connectQuicOnCore
import com.ditchoom.socket.quic.core.demux.loopbackV4
import com.ditchoom.socket.quic.core.testing.platformQuicheApi
import com.ditchoom.socket.quic.core.testing.platformTlsConfig
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.readEach
import com.ditchoom.socket.quic.resolveStreamReadPolicy
import com.ditchoom.socket.quic.resolveStreamWritePolicy
import com.ditchoom.socket.quic.session.QuicEarlyDataOutcome
import com.ditchoom.socket.quic.session.QuicResumption
import com.ditchoom.socket.quic.session.QuicSessionCache
import com.ditchoom.socket.quic.session.QuicSessionKey
import com.ditchoom.socket.quic.session.QuicSessionStore
import com.ditchoom.socket.quic.session.QuicSessionTicket
import com.ditchoom.socket.quic.session.QuicSessionTicketState
import com.ditchoom.socket.testkit.flight.recordedBlocking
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
            val serverOptions = options.copy(earlyData = ServerEarlyData.Accepted)
            val listener =
                CoreListener(
                    coreServe(
                        bind = loopbackV4(),
                        tls = platformTlsConfig(),
                        options = serverOptions,
                        factory = BufferFactory.network(),
                        api = hold,
                        readPolicy = resolveStreamReadPolicy(serverOptions),
                        writePolicy = resolveStreamWritePolicy(serverOptions),
                        stack = testNetStack,
                    ),
                )
            val origins = Channel<QuicStreamOrigin>(Channel.UNLIMITED)
            val serving =
                launch {
                    listener.serve {
                        val connection = this
                        connection.handleStreams { incoming ->
                            when (incoming) {
                                is QuicStream -> {
                                    incoming.receive.markReplaySafe()
                                    origins.send(incoming.receive.origin)
                                    incoming.receive.seam.readEach { }
                                }
                                is QuicReceiveStream -> incoming.seam.readEach { }
                            }
                        }
                    }
                }
            try {
                val peer = QuicPeer.Candidates(listOf(QuicEndpoint(ResolvedAddress(LOOPBACK, IpFamily.V4), listener.port)), "localhost")
                val cache = FirstTicket()
                connectQuicOnCore(peer, options.copy(sessionStore = QuicSessionStore.Supplied(cache)), TransportConfig.Default, WAIT) {
                    withTimeout(WAIT) { cache.issued.await() }
                }.getOrElse { throw AssertionError("first connect: $it") }

                hold.holdHandshakes()
                val early =
                    QuicResumption.ResumeWithEarlyData(withTimeout(WAIT) { cache.issued.await() }) {
                        repeat(STREAMS) { i ->
                            val stream = openStream().orFail()
                            val request = bufferFactory.allocate(REQUEST)
                            request.writeString("$i:".padEnd(REQUEST, 'x'), Charset.UTF8)
                            request.resetForRead()
                            stream.send.sendAndFinish(request, WAIT)
                            request.freeNativeMemory()
                        }
                    }
                val resumed =
                    connectQuicOnCore(peer, options.copy(resumption = early), TransportConfig.Default, WAIT) { connection ->
                        val seen = ArrayList<QuicStreamOrigin>(STREAMS)
                        withTimeoutOrNull(WAIT) { repeat(STREAMS) { seen += origins.receive() } }
                        assertTrue(hold.holding, "the server's handshake was held while the streams arrived")
                        hold.release()
                        val waited = STREAMS - seen.size
                        assertEquals(0, waited, "$waited of $STREAMS streams the 0-RTT block wrote waited for the handshake")
                        val late = seen.count { it !is QuicStreamOrigin.Early }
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
                listener.close()
            }
        }

    /** Hands the first ticket a server issues to [issued]. */
    private class FirstTicket : QuicSessionCache {
        val issued = CompletableDeferred<QuicSessionTicket>()

        override fun take(server: QuicSessionKey): QuicSessionTicketState = QuicSessionTicketState.NotIssued

        override fun keep(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) {
            issued.complete(ticket)
        }

        override fun restore(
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
            QuicOptions(
                applicationProtocols = listOf(ApplicationProtocol("test")),
                peerVerification = PeerVerification.Skipped,
                idleTimeout = IdleTimeout.After(10.seconds),
                sessionStore = QuicSessionStore.NotKept,
            )
    }
}
