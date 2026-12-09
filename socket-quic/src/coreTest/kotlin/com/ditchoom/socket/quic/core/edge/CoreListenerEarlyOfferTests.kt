package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.flow.writeFully
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.HandshakeHoldApi
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.MigrationPolicy
import com.ditchoom.socket.quic.PeerVerification
import com.ditchoom.socket.quic.QuicByteStream
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.QuicStreamOrigin
import com.ditchoom.socket.quic.ScopedReadResult
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.ServerEarlyData
import com.ditchoom.socket.quic.core.conn.MismatchResponse
import com.ditchoom.socket.quic.core.demux.loopbackV4
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.platformQuicheApi
import com.ditchoom.socket.quic.core.testing.platformTlsConfig
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.read
import com.ditchoom.socket.quic.readEach
import com.ditchoom.socket.quic.session.QuicResumption
import com.ditchoom.socket.quic.session.QuicSessionTicket
import com.ditchoom.socket.quic.session.QuicSessionTicketState
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The public listener hands a connection over when its client's 0-RTT is accepted, as [com.ditchoom.socket.quic.QuicListener]
 * says, not only once the handshake completes: a server that serves early requests through `serve` answers
 * one while the client's Finished is still held, and a connection whose handshake is held does not hold back the ones
 * after it.
 */
class CoreListenerEarlyOfferTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    private val clientOptions =
        QuicOptions(
            applicationProtocols = listOf(PROTOCOL),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(10.seconds),
            migration = MigrationPolicy.Manual,
        )

    @Test
    fun serveHandsOverAnEarlyConnectionBeforeItsHandshakeCompletes() =
        recordedBlocking {
            withTimeout(60.seconds) {
                val hold = HandshakeHoldApi(platformQuicheApi())
                val listener = CoreListener(heldServer(hold))
                val handled = Channel<QuicStreamOrigin>(Channel.UNLIMITED)
                val serving =
                    launch {
                        listener.serve {
                            val connection = this
                            connection.handleStreams { incoming ->
                                val (send, receive) = assertIs<QuicStream>(incoming)
                                receive.markReplaySafe()
                                val payload = StringBuilder()
                                receive.seam.readEach { payload.append(it.readString(it.remaining(), Charset.UTF8)) }
                                handled.send(receive.origin)
                                send.seam.write(text("ack:$payload"), SendEnd.Finish)
                            }
                        }
                    }
                try {
                    val ticket = firstConnection(listener.port)
                    withTimeout(STEP) { handled.receive() }

                    hold.holdHandshakes()
                    val reply =
                        earlyReconnect(listener.port, ticket) { stream ->
                            // Bounded below the idle timeout: a listener that waits for the held handshake never
                            // starts the handler, and the read would only end with the connection.
                            val reply = withTimeout(OFFER_BOUND) { stream.readText(STEP) }
                            assertTrue(hold.holding, "the reply arrived while the client's Finished was held")
                            withTimeout(STEP) { hold.awaitFirstDrop() }
                            hold.release()
                            reply
                        }
                    assertIs<QuicStreamOrigin.Early>(withTimeout(STEP) { handled.receive() }, "the request travelled as 0-RTT")
                    assertEquals("ack:$EARLY_PAYLOAD", reply)
                } finally {
                    serving.cancel()
                    listener.close()
                }
            }
        }

    // ---- harness --------------------------------------------------------------------------------

    private suspend fun heldServer(hold: HandshakeHoldApi): CoreServer =
        coreServe(
            mismatch = MismatchResponse.Fail,
            bind = loopbackV4(),
            tls = platformTlsConfig(),
            options = clientOptions.copy(earlyData = ServerEarlyData.Accepted),
            factory = BufferFactory.network(),
            api = hold,
            stack = testNetStack,
            readPolicy = ReadPolicy.Bounded(STEP),
            writePolicy = WritePolicy.Bounded(STEP),
        )

    private suspend fun firstConnection(port: Int): QuicSessionTicket {
        val client = connectCore(port, loops = loops, options = clientOptions)
        try {
            assertEquals("ack:$FIRST_PAYLOAD", client.connection.openStream().exchange(FIRST_PAYLOAD))
            val issued = withTimeout(STEP) { client.connection.sessionTicket.first { it is QuicSessionTicketState.Issued } }
            return assertIs<QuicSessionTicketState.Issued>(issued).ticket
        } finally {
            client.connection.close(QuicError.NoError)
        }
    }

    private suspend fun <R> earlyReconnect(
        port: Int,
        ticket: QuicSessionTicket,
        onStream: suspend (QuicReceiveStream) -> R,
    ): R {
        val early = CompletableDeferred<QuicReceiveStream>()
        val options =
            clientOptions.copy(
                resumption =
                    QuicResumption.ResumeWithEarlyData(ticket) {
                        val (send, receive) = openStream().orFail()
                        send.sendAndFinish(text(EARLY_PAYLOAD), STEP)
                        early.complete(receive)
                    },
            )
        val client = connectCore(port, loops = loops, options = options)
        try {
            return onStream(withTimeout(STEP) { early.await() })
        } finally {
            client.connection.close(QuicError.NoError)
        }
    }

    private suspend fun QuicByteStream.exchange(payload: String): String {
        writeFully(text(payload), STEP)
        shutdownSend()
        return readToEnd()
    }

    private suspend fun QuicByteStream.readToEnd(): String {
        val sb = StringBuilder()
        while (true) {
            when (val chunk = read(STEP) { it.readString(it.remaining(), Charset.UTF8) }) {
                is ScopedReadResult.Data -> sb.append(chunk.value)
                ScopedReadResult.End, ScopedReadResult.Reset -> return sb.toString()
            }
        }
    }

    private fun text(payload: String): ReadBuffer {
        val out = BufferFactory.deterministic().allocate(payload.length)
        out.writeString(payload, Charset.UTF8)
        out.resetForRead()
        return out
    }

    private companion object {
        val PROTOCOL = ApplicationProtocol("early-offer-test")
        const val FIRST_PAYLOAD = "first"
        const val EARLY_PAYLOAD = "early-hello"
        val STEP: Duration = 20.seconds

        /** Well inside the 10 s idle timeout, so a listener that never hands the connection over fails here, by name. */
        val OFFER_BOUND: Duration = 5.seconds
    }
}
