package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.Charset
import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicEarlyDataOutcome
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicResumption
import com.ditchoom.socket.quic.QuicResumptionOutcome
import com.ditchoom.socket.quic.QuicSessionCache
import com.ditchoom.socket.quic.QuicSessionKey
import com.ditchoom.socket.quic.QuicSessionStore
import com.ditchoom.socket.quic.QuicSessionTicket
import com.ditchoom.socket.quic.QuicSessionTicketState
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.QuicStreamOrigin
import com.ditchoom.socket.quic.connectQuicOnCore
import com.ditchoom.socket.quic.core.testing.coreTest
import com.ditchoom.socket.quic.core.testing.platformTlsConfig
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.readEach
import com.ditchoom.socket.quic.serveQuicOnCore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * What a client's 0-RTT block writes travels in its first flight as 0-RTT, all of it the congestion window lets go: the
 * first flight is not paced past the handshake's completion, which would turn the early data into 1-RTT data.
 */
class CoreEarlyFlightTests {
    @Test
    fun everyStreamTheEarlyBlockWritesArrivesAsEarlyData() =
        coreTest("CoreEarlyFlightTests.everyStreamTheEarlyBlockWritesArrivesAsEarlyData") {
            val origins = Channel<QuicStreamOrigin>(Channel.UNLIMITED)
            serveQuicOnCore(0, LOOPBACK, platformTlsConfig(), options.copy(enableEarlyData = true)) { listener ->
                val serving =
                    launch {
                        listener.handleConnections { connection ->
                            connection.handleStreams { incoming ->
                                when (incoming) {
                                    is QuicStream -> {
                                        incoming.receive.markReplaySafe()
                                        origins.send(incoming.receive.origin)
                                        incoming.receive.readEach { }
                                    }
                                    is QuicReceiveStream -> incoming.readEach { }
                                }
                            }
                        }
                    }
                val peer = QuicPeer.Candidates(listOf(QuicEndpoint(ResolvedAddress(LOOPBACK, IpFamily.V4), listener.port)), "localhost")
                val cache = FirstTicket()
                connectQuicOnCore(peer, options.copy(sessionStore = QuicSessionStore.Supplied(cache)), TransportConfig(), WAIT) {
                    withTimeout(WAIT) { cache.issued.await() }
                }.getOrElse { throw AssertionError("first connect: $it") }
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
                    connectQuicOnCore(peer, options.copy(resumption = early), TransportConfig(), WAIT) { it.handshake.resumption }
                assertEquals<QuicResumptionOutcome>(
                    QuicResumptionOutcome.Resumed(QuicEarlyDataOutcome.Accepted),
                    assertIs<QuicConnect.Connected<QuicResumptionOutcome>>(resumed, "$resumed").value,
                )
                val seen = List(STREAMS) { withTimeout(WAIT) { origins.receive() } }
                val late = seen.count { it !is QuicStreamOrigin.Early }
                assertEquals(0, late, "$late of $STREAMS streams the 0-RTT block wrote arrived after the handshake: $seen")
                serving.cancel()
            }
            Unit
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
                alpnProtocols = listOf("test"),
                verifyPeer = false,
                idleTimeout = 10.seconds,
                sessionStore = QuicSessionStore.NotKept,
            )
    }
}
