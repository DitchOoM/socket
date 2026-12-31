package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.writeFully
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.ByteStreamOrigin
import com.ditchoom.quic.quiche.HandshakeHoldApi
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.demux.loopbackV4
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.readEach
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol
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

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The public listener hands a connection over when its client's 0-RTT is accepted, as [com.ditchoom.quic.QuicListener]
 * says, not only once the handshake completes: a server that serves early requests through `serve` answers
 * one while the client's Finished is still held, and a connection whose handshake is held does not hold back the ones
 * after it.
 */
class CoreListenerEarlyOfferTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    private val clientOptions =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(PROTOCOL))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withMigration(ClientMigration.Never)

    @Test
    fun serveHandsOverAnEarlyConnectionBeforeItsHandshakeCompletes() =
        recordedBlocking {
            withTimeout(60.seconds) {
                val hold = HandshakeHoldApi(platformQuicheApi())
                val listener = CoreListener(heldServer(hold), Serves.Early)
                val handled = Channel<ByteStreamOrigin>(Channel.UNLIMITED)
                val serving =
                    launch {
                        listener.serve {
                            val connection = this
                            connection.acceptReplaySafe { stream, origin ->
                                val payload = StringBuilder()
                                stream.receive.seam.readEach { payload.append(it.readText(it.remaining())) }
                                handled.send(origin)
                                stream.send.seam.write(text("ack:$payload"), SendEnd.Finish)
                            }
                        }
                    }
                try {
                    val ticket = firstConnection(listener.port.number)
                    withTimeout(STEP) { handled.receive() }

                    hold.holdHandshakes()
                    val reply =
                        earlyReconnect(listener.port.number, ticket) { stream ->
                            // Bounded below the idle timeout: a listener that waits for the held handshake never
                            // starts the handler, and the read would only end with the connection.
                            val reply = withTimeout(OFFER_BOUND) { stream.readText(STEP) }
                            assertTrue(hold.holding, "the reply arrived while the client's Finished was held")
                            withTimeout(STEP) { hold.awaitFirstDrop() }
                            hold.release()
                            reply
                        }
                    assertIs<ByteStreamOrigin.Early>(withTimeout(STEP) { handled.receive() }, "the request travelled as 0-RTT")
                    assertEquals("ack:$EARLY_PAYLOAD", reply)
                } finally {
                    serving.cancel()
                    listener.closeAll()
                }
            }
        }

    // ---- harness --------------------------------------------------------------------------------

    private suspend fun heldServer(hold: HandshakeHoldApi): CoreServer =
        coreServe(
            mismatch = MismatchResponse.Fail,
            bind = loopbackV4(),
            tls = platformTlsConfig(),
            options = clientOptions.forServer().withEarlyDataRule(EarlyDataRule.Accepted),
            factory = leakedMemory(),
            api = hold,
            stack = testNetStack,
            readPolicy = Deadline.Within(STEP),
            writePolicy = Deadline.Within(STEP),
            config = ServerConfig(clocks = realClock.clocks),
            clock = realClock,
        )

    private suspend fun firstConnection(port: Int): QuicSessionTicket {
        val client = connectCore(realClock, port, loops = loops, options = clientOptions)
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
            clientOptions.withResumption(
                QuicResumption.ResumeWithEarlyData(ticket) {
                    val (send, receive) = open().orFail()
                    send.sendAndFinish(text(EARLY_PAYLOAD), STEP)
                    early.complete(receive)
                },
            )
        val client = connectCore(realClock, port, loops = loops, options = options)
        try {
            return onStream(withTimeout(STEP) { early.await() })
        } finally {
            client.connection.close(QuicError.NoError)
        }
    }

    private suspend fun QuicByteStream.exchange(payload: String): String {
        writeFully(text(payload), STEP)
        finishWriting()
        return readToEnd()
    }

    private suspend fun QuicByteStream.readToEnd(): String {
        val sb = StringBuilder()
        while (true) {
            when (val chunk = read(STEP) { it.readText(it.remaining()) }) {
                is ScopedReadResult.Data -> sb.append(chunk.value)
                ScopedReadResult.End, ScopedReadResult.Reset -> return sb.toString()
            }
        }
    }

    private fun text(payload: String): ReadBuffer {
        val out = BufferFactory.deterministic().allocate(payload.length.bytes)
        out.writeText(payload)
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
