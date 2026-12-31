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
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.ByteStreamOrigin
import com.ditchoom.quic.quiche.HandshakeHold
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
import com.ditchoom.quic.session.QuicEarlyDataOutcome
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A server that accepts 0-RTT runs its handler on arrival, before the handshake completes, and keeps a replayable request
 * away from a handler that did not ask for it, on the run-to-completion core's server.
 *
 * Each test resumes a session with a request written as 0-RTT while [HandshakeHoldApi] drops the client's Handshake
 * packets at the server's quiche, so the server receives the request but never the client's Finished: its handshake
 * stays incomplete for as long as the test holds it, and nothing the handler does can be explained by confirmation
 * having happened.
 */
class CoreEarlyDataServerTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    private val clientOptions =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(PROTOCOL))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withMigration(ClientMigration.Never)

    private val serverOptions = clientOptions.forServer().withEarlyDataRule(EarlyDataRule.Accepted)

    /** What the server handler saw on one connection. */
    private data class Seen(
        val stateAtStart: ConnectionPhase,
        val origin: ByteStreamOrigin,
        val payload: String,
        val stateAtRead: ConnectionPhase,
        val heldAtRead: Boolean,
    )

    @Test
    fun aHandlerThatMarksAnEarlyStreamReplaySafeAnswersItBeforeTheHandshakeCompletes() =
        recordedBlocking {
            withTimeout(60.seconds) {
                withHeldServer { server, hold ->
                    val seen = Channel<Seen>(Channel.UNLIMITED)
                    val serving =
                        serve(server) {
                            val stateAtStart = state.value
                            val stream = acceptStream()
                            stream.markReplaySafe()
                            val payload = stream.readToEnd()
                            seen.send(Seen(stateAtStart, stream.origin, payload, state.value, hold.holding))
                            stream.writeFullyAndShutdownSend(text("ack:$payload"), STREAM_DEADLINE)
                        }
                    try {
                        val ticket = firstConnection(server.port)
                        withTimeout(STEP) { seen.receive() }

                        hold.holdHandshakes()
                        val reply =
                            earlyReconnect(server.port, ticket) { stream ->
                                val reply = stream.readToEnd()
                                // Every Handshake datagram since holdHandshakes() has been dropped, so the server
                                // cannot have completed its handshake. The reply can reach the client before its
                                // own Finished reaches the hold: both leave the client's same flight. So the drop
                                // that proves the hold intercepted it is awaited after, not asserted here.
                                assertTrue(hold.holding, "the reply arrived while the client's Finished was held")
                                withTimeout(STEP) { hold.awaitFirstDrop() }
                                hold.release()
                                reply
                            }
                        val early = withTimeout(STEP) { seen.receive() }
                        assertEquals(ConnectionPhase.Handshaking, early.stateAtStart, "the handler starts on arrival. Saw $early")
                        assertIs<ByteStreamOrigin.Early>(early.origin, "the request travelled as 0-RTT. Saw $early")
                        assertEquals(EARLY_PAYLOAD, early.payload)
                        assertEquals(
                            ConnectionPhase.Handshaking,
                            early.stateAtRead,
                            "a stream marked replay-safe is read without waiting for confirmation. Saw $early",
                        )
                        assertEquals("ack:$EARLY_PAYLOAD", reply)
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    @Test
    fun aListenerHandlerAnswersAReplaySafeEarlyStreamBeforeTheHandshakeCompletes() =
        recordedBlocking {
            withTimeout(60.seconds) {
                withHeldServer { server, hold ->
                    val origins = Channel<ByteStreamOrigin>(Channel.UNLIMITED)
                    val serving = launch { CoreListener(server, Serves.Early).serve { answerReplaySafe(origins) } }
                    try {
                        val ticket = firstConnection(server.port)
                        withTimeout(STEP) { origins.receive() }

                        hold.holdHandshakes()
                        val reply =
                            earlyReconnect(server.port, ticket) { stream ->
                                val reply = withTimeoutOrNull(HELD_REPLY) { stream.readToEnd() }
                                assertTrue(hold.holding, "the reply was awaited while the client's Finished was held")
                                withTimeout(STEP) { hold.awaitFirstDrop() }
                                hold.release()
                                reply
                            }
                        assertEquals(
                            "ack:$EARLY_PAYLOAD",
                            reply,
                            "the listener's handler answers a replay-safe early stream while the handshake is incomplete",
                        )
                        assertIs<ByteStreamOrigin.Early>(withTimeout(STEP) { origins.receive() })
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /** Answers every request stream with `ack:` and its payload, read without waiting for confirmation. */
    private suspend fun QuicConnection.answerReplaySafe(origins: Channel<ByteStreamOrigin>) {
        acceptReplaySafe { stream, origin ->
            val payload = StringBuilder()
            stream.receive.seam.readEach { payload.append(it.readText(it.remaining())) }
            origins.send(origin)
            stream.send.seam.write(text("ack:$payload"), SendEnd.Finish, Deadline.Within(STREAM_DEADLINE))
        }
    }

    @Test
    fun aHandlerThatDoesNotOptInReadsNoEarlyByteBeforeTheHandshakeIsConfirmed() =
        recordedBlocking {
            withTimeout(60.seconds) {
                withHeldServer { server, hold ->
                    val seen = Channel<Seen>(Channel.UNLIMITED)
                    val accepted = Channel<Pair<ConnectionPhase, ByteStreamOrigin>>(Channel.UNLIMITED)
                    val serving =
                        serve(server) {
                            val stateAtStart = state.value
                            val stream = acceptStream()
                            accepted.send(state.value to stream.origin)
                            val payload = stream.readToEnd()
                            seen.send(Seen(stateAtStart, stream.origin, payload, state.value, hold.holding))
                            stream.writeFullyAndShutdownSend(text("ack:$payload"), STREAM_DEADLINE)
                        }
                    try {
                        val ticket = firstConnection(server.port)
                        withTimeout(STEP) { accepted.receive() }
                        withTimeout(STEP) { seen.receive() }

                        hold.holdHandshakes()
                        val reply =
                            earlyReconnect(server.port, ticket) { stream ->
                                val (stateAtAccept, origin) = withTimeout(STEP) { accepted.receive() }
                                assertEquals(
                                    ConnectionPhase.Handshaking,
                                    stateAtAccept,
                                    "the handler had the stream before confirmation",
                                )
                                assertIs<ByteStreamOrigin.Early>(origin)
                                withTimeout(STEP) { hold.awaitFirstDrop() }
                                assertTrue(
                                    seen.isEmpty,
                                    "the handler read an early byte with its handshake incomplete: ${seen.tryReceive()}",
                                )
                                hold.release()
                                stream.readToEnd()
                            }
                        val late = withTimeout(STEP) { seen.receive() }
                        assertEquals(ConnectionPhase.Handshaking, late.stateAtStart, "the handler starts on arrival. Saw $late")
                        assertEquals(EARLY_PAYLOAD, late.payload)
                        assertIs<ConnectionPhase.Established>(late.stateAtRead, "the read waited for confirmation. Saw $late")
                        assertTrue(!late.heldAtRead, "the read returned only after the Finished was let through. Saw $late")
                        assertEquals("ack:$EARLY_PAYLOAD", reply)
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    @Test
    fun aHandshakeThatFailsAfterTheHandlerStartedClosesItTypedAndTheServerServesTheNext() =
        recordedBlocking {
            withTimeout(60.seconds) {
                withHeldServer(
                    serverOptions.withIdleTimeout((IdleTimeout.After.of(SHORT_IDLE) as IdleTimeout.After.Made.Ok).timeout),
                ) { server, hold ->
                    val outcomes = Channel<HandlerOutcome>(Channel.UNLIMITED)
                    val serving =
                        serve(server) {
                            val stateAtStart = state.value
                            try {
                                val stream = acceptStream()
                                val payload = stream.readToEnd()
                                stream.writeFullyAndShutdownSend(text("ack:$payload"), STREAM_DEADLINE)
                                outcomes.send(HandlerOutcome.Served(stateAtStart, payload))
                            } catch (e: QuicCloseException) {
                                outcomes.trySend(HandlerOutcome.Closed(stateAtStart, e))
                                throw e
                            } catch (e: CancellationException) {
                                // The connection's end may cancel a parked handler with the QuicCloseException as the
                                // cause. Which of the two reaches the handler is a race between its parked read and
                                // the end.
                                val close = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<QuicCloseException>().firstOrNull()
                                outcomes.trySend(
                                    close?.let { HandlerOutcome.Closed(stateAtStart, it) } ?: HandlerOutcome.Cancelled(stateAtStart, e),
                                )
                                throw e
                            }
                        }
                    try {
                        val ticket = firstConnection(server.port)
                        assertIs<HandlerOutcome.Served>(withTimeout(STEP) { outcomes.receive() })

                        hold.holdHandshakes()
                        coroutineScope {
                            val client = async { earlyReconnect(server.port, ticket) { stream -> stream.readToItsEnd() } }
                            val failed =
                                withTimeoutOrNull(STEP) { outcomes.receive() }
                                    ?: fail("no handler outcome; client still reading: ${client.isActive}")
                            assertIs<HandlerOutcome.Closed>(failed, "the handler must see its connection end, typed. Saw $failed")
                            assertEquals(
                                ConnectionPhase.Handshaking,
                                failed.stateAtStart,
                                "the handler started before the handshake failed",
                            )
                            // The server sends no CONNECTION_CLOSE when it idles out, so the client ends on its own:
                            // its next packet draws the server's stateless reset (RFC 9000 §10.3), or its own idle
                            // timeout passes first. Either end is typed, and the test waits for it rather than racing
                            // it with a cancel.
                            val ended =
                                assertIs<ScopedRead.End.ConnectionEnded>(
                                    withTimeout(STEP) { client.await() },
                                    "the abandoned client's stream ends with its connection",
                                )
                            assertTrue(
                                ended.end == QuicConnectionEnd.Network.Unexplained || ended.end is QuicConnectionEnd.TimedOut.Idle,
                                "the client is reset by the server or idles out. Saw ${ended.end}",
                            )
                        }

                        hold.release()
                        val client = connectCore(realClock, server.port, loops = loops, options = clientOptions)
                        val next =
                            try {
                                client.connection.openStream().exchange(LATE_PAYLOAD)
                            } finally {
                                client.connection.close(QuicError.NoError)
                            }
                        assertEquals("ack:$LATE_PAYLOAD", next, "the server keeps serving after one connection's handshake failed")
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    private sealed interface HandlerOutcome {
        data class Served(
            val stateAtStart: ConnectionPhase,
            val payload: String,
        ) : HandlerOutcome

        data class Closed(
            val stateAtStart: ConnectionPhase,
            val error: QuicCloseException,
        ) : HandlerOutcome

        data class Cancelled(
            val stateAtStart: ConnectionPhase,
            val cause: CancellationException,
        ) : HandlerOutcome
    }

    // ---- harness --------------------------------------------------------------------------------

    /** A core server whose quiche drops inbound Handshake datagrams while [HandshakeHold.holding]. */
    private suspend fun withHeldServer(
        options: QuicServerOptions = serverOptions,
        block: suspend CoroutineScope.(CoreServer, HandshakeHold) -> Unit,
    ) {
        val api = HandshakeHoldApi(platformQuicheApi())
        val server =
            coreServe(
                mismatch = MismatchResponse.Fail,
                bind = loopbackV4(),
                tls = platformTlsConfig(),
                options = options,
                factory = leakedMemory(),
                api = api,
                readPolicy = Deadline.Within(DEADLINE),
                writePolicy = Deadline.Within(DEADLINE),
                stack = testNetStack,
                config = ServerConfig(clocks = realClock.clocks),
                clock = realClock,
            )
        try {
            coroutineScope { block(server, api) }
        } finally {
            server.close()
        }
    }

    /** Runs [handler] for every connection [server] starts: each on its own, the connection closing when it returns or fails. */
    private fun CoroutineScope.serve(
        server: CoreServer,
        handler: suspend CoreConnection.() -> Unit,
    ): Job =
        launch {
            val serving = this
            server.eachConnection { connection ->
                serving.launch {
                    try {
                        connection.handler()
                    } catch (ended: Exception) {
                        // The test asserts on what its handler saw; the handler's end is the connection's.
                    } finally {
                        connection.closeNow(QuicError.NoError)
                    }
                }
            }
        }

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

    /** Resume with [ticket], writing [EARLY_PAYLOAD] as 0-RTT, and hand its stream to [onStream]. */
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
                    send.sendAndFinish(text(EARLY_PAYLOAD), STREAM_DEADLINE)
                    early.complete(receive)
                },
            )
        val client = connectCore(realClock, port, loops = loops, options = options)
        try {
            assertEquals(
                QuicResumptionOutcome.Resumed(QuicEarlyDataOutcome.Accepted),
                client.connection.resumption,
                "0-RTT must be accepted",
            )
            return onStream(withTimeout(STEP) { early.await() })
        } finally {
            client.connection.close(QuicError.NoError)
        }
    }

    private suspend fun QuicByteStream.exchange(payload: String): String {
        writeFully(text(payload), STREAM_DEADLINE)
        finishWriting()
        return readToEnd()
    }

    private suspend fun QuicReceiveStream.readToEnd(): String = readText(STREAM_DEADLINE)

    private suspend fun QuicByteStream.readToEnd(): String {
        val sb = StringBuilder()
        while (true) {
            when (val chunk = read(STREAM_DEADLINE) { it.readText(it.remaining()) }) {
                is ScopedReadResult.Data -> sb.append(chunk.value)
                ScopedReadResult.End, ScopedReadResult.Reset -> return sb.toString()
            }
        }
    }

    /** Reads to the stream's end, dropping its bytes, and returns that end; the test fails on a read that had none. */
    private suspend fun QuicReceiveStream.readToItsEnd(): ScopedRead.End {
        while (true) {
            seam.read(Deadline.Within(STREAM_DEADLINE)) { }.fold(
                { },
                { why -> return why as? ScopedRead.End ?: fail("stream ${id.id} read nothing: $why") },
            )
        }
    }

    private fun text(payload: String): ReadBuffer {
        val out = BufferFactory.deterministic().allocate(payload.length.bytes)
        out.writeText(payload)
        out.resetForRead()
        return out
    }

    private companion object {
        val PROTOCOL = ApplicationProtocol("early-test")
        const val FIRST_PAYLOAD = "first"
        const val EARLY_PAYLOAD = "early-hello"
        const val LATE_PAYLOAD = "late-hello"
        val DEADLINE: Duration = 20.seconds
        val STREAM_DEADLINE: Duration = 20.seconds
        val STEP: Duration = 20.seconds

        /** How long a reply is awaited while the handshake is held: many loopback round trips. */
        val HELD_REPLY: Duration = 5.seconds

        /** The idle timeout that ends the held handshake in the failure test. */
        val SHORT_IDLE: Duration = 2.seconds
    }
}
