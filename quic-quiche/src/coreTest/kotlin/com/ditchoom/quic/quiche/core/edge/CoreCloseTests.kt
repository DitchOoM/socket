package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.ToConvert)

/**
 * Closing a core connection over a real loopback socket, on every platform: every call still waiting fails with the
 * typed close once the end is published, a write parked on the peer's flow window is refused at the close point, and
 * once the connection's linger is over every buffer it took from the caller's factory is back.
 */
class CoreCloseTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun everyWaitingCallFailsWithTheTypedCloseAndSeesTheEndAlreadyPublished() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { connection ->
                connection.acceptStream().read(10.seconds) { it.position(it.limit()) }
                awaitCancellation()
            }) { server ->
                val client = connectCore(realClock, server.port, loops = loops)
                val connection = client.connection
                val stream = connection.openStream()
                stream.writeFully(
                    BufferFactory
                        .deterministic()
                        .allocate(1.bytes)
                        .apply { writeByte(1) }
                        .also { it.resetForRead() },
                    10.seconds,
                )
                val parked =
                    listOf(
                        async { failureOf(connection, "a parked read") { stream.read(10.seconds) } },
                        async { failureOf(connection, "a parked accept") { connection.acceptStream() } },
                    )
                delay(PARK)
                connection.close(QuicError.NoError)
                for (failure in parked.map { it.await() }) {
                    assertEquals<QuicConnectionEnd>(
                        QuicConnectionEnd.ByASide.ByLocal(QuicError.NoError),
                        failure.reason,
                        "${failure.call} failed typed",
                    )
                    assertTrue(failure.endPublished, "${failure.call} failed after the end was published")
                }
            }
        }

    @Test
    fun aWriteParkedOnThePeersFlowWindowIsRefusedAtTheClosePointAndTheCloseReturns() =
        recordedBlocking {
            val serverRead = CompletableDeferred<Unit>()
            val refused = CompletableDeferred<Unit>()
            withCoreServer(realClock, onConnection = { connection ->
                // Reads once, then never again: the stream's flow window fills.
                connection.acceptStream().read(10.seconds) { it.position(it.limit()) }
                serverRead.complete(Unit)
                // The close waits for this peer to be done. It is, once the write was refused.
                refused.await()
                connection.close(QuicError.NoError)
            }) { server ->
                val client = connectCore(realClock, server.port, loops = loops)
                val stream = client.connection.openStream()
                val write =
                    async {
                        failureOf(client.connection, "a parked write") {
                            stream.writeFully(BufferPool.io.allocate(BEYOND_WINDOW.bytes), 10.seconds)
                        }
                    }
                serverRead.await()
                delay(PARK)
                val close = launch { client.connection.close(QuicError.NoError) }
                val failure = write.await()
                assertFalse(failure.endPublished, "the write waited for the connection's end")
                refused.complete(Unit)
                close.join()
                assertEquals<QuicConnectionEnd>(QuicConnectionEnd.ByASide.ByLocal(QuicError.NoError), failure.reason)
                assertEquals<QuicCloseCircumstance>(QuicCloseCircumstance.Ended, failure.circumstance, "refused at the close point")
            }
        }

    @Test
    fun streamDataHeldAtThePeersCloseAndNeverReadIsGivenBackOnceTheApplicationClosesTheConnection() =
        recordedBlocking {
            heldAtThePeersClose(read = false)
        }

    @Test
    fun streamDataHeldAtThePeersCloseAndReadIsGivenBackOnceTheApplicationClosesTheConnection() =
        recordedBlocking {
            heldAtThePeersClose(read = true)
        }

    /** The server writes and closes; the client's connection holds what arrived; [read] or not, every buffer comes back. */
    private suspend fun heldAtThePeersClose(read: Boolean) {
        val tracked = TrackedFactory()
        withCoreServer(realClock, onConnection = { connection ->
            connection.openStream().writeFully(
                BufferFactory
                    .deterministic()
                    .allocate(HELD.bytes)
                    .also { it.position(HELD) }
                    .also { it.resetForRead() },
                10.seconds,
            )
            connection.close(QuicError.NoError)
        }) { server ->
            // The loop takes its own memory from the factory of the first connection placed on it: not the tracked one.
            connectCore(realClock, server.port, loops = loops, options = acceptingClientOptions).connection.close(QuicError.NoError)
            val client = connectCore(realClock, server.port, loops = loops, options = acceptingClientOptions, factory = tracked)
            assertTrue(eventually(within = 10.seconds) { client.connection.end() is EdgeEnd.Ended }, "the server's close arrived")
            val stream = client.connection.acceptStream()
            if (read) {
                var got = 0
                try {
                    while (stream.read(10.seconds) { got += it.remaining() } is com.ditchoom.quic.quiche.ScopedReadResult.Data<*>) Unit
                } catch (closed: QuicCloseException) {
                    // The server never finished the stream: after what was held, the read meets the close.
                }
                assertEquals(HELD, got, "what was held was read")
            }
            // The application is done with the connection: what it never read goes back.
            client.connection.close(QuicError.NoError)
            assertTrue(
                eventually(within = 10.seconds) { tracked.live() == 0 },
                "${tracked.live()} buffers still live once the application closed the connection (read=$read): ${client.conn.life()::class.simpleName}",
            )
        }
    }

    @Test
    fun onceItsLingerIsOverAClosedConnectionHasGivenBackEveryBufferItTook() =
        recordedBlocking {
            val tracked = TrackedFactory()
            withCoreServer(realClock, onConnection = { connection ->
                val stream = connection.acceptStream()
                while (true) stream.read(10.seconds) { stream.writeFully(it, 10.seconds) }
            }) { server ->
                // The loop takes its own memory from the factory of the first connection placed on it: not the tracked one.
                connectCore(realClock, server.port, loops = loops).connection.close(QuicError.NoError)
                val clients = ArrayList<CoreClient>()
                repeat(ROUNDS) { round ->
                    val client = connectCore(realClock, server.port, loops = loops, factory = tracked)
                    clients += client
                    val payload = ByteArray(ECHO) { (it + round).toByte() }
                    val stream = client.connection.openStream()
                    val echoed = echoOver(stream, payload)
                    assertEquals(payload.toList(), echoed.toList())
                    client.connection.close(QuicError.NoError)
                }
                // Each connection's memory, its close's copy included, goes back once its linger ends: the loops stay up.
                assertTrue(
                    eventually(within = 10.seconds) { tracked.live() == 0 },
                    "${tracked.live()} buffers still live after $ROUNDS connections closed and lingered: " +
                        clients.map { it.conn.life()::class.simpleName },
                )
            }
        }

    @Test
    fun aServerConnectionTheApplicationClosesLeavesTheServersRoutesOnceItsLingerIsOver() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { connection ->
                connection.acceptStream().read(10.seconds) { it.position(it.limit()) }
                connection.close(QuicError.NoError)
            }) { server ->
                val client = connectCore(realClock, server.port, loops = loops)
                val stream = client.connection.openStream()
                stream.writeFully(
                    BufferFactory
                        .deterministic()
                        .allocate(1.bytes)
                        .apply { writeByte(1) }
                        .also { it.resetForRead() },
                    10.seconds,
                )
                val failure = failureOf(client.connection, "a read the server's close ends") { stream.read(10.seconds) }
                assertEquals(
                    QuicError.NoError,
                    assertIs<QuicConnectionEnd.ByASide.ByPeerTransport>(failure.reason).error,
                    "the client read the server's close",
                )
                assertTrue(
                    eventually(within = 10.seconds) { server.parts.connections == 0 },
                    "the server still routes to the closed connection",
                )
            }
        }

    /** How a waiting call failed: its typed reason and circumstance, and whether its connection's end was already published. */
    private class Failure(
        val call: String,
        val reason: QuicConnectionEnd,
        val circumstance: QuicCloseCircumstance,
        val endPublished: Boolean,
    )

    /** Runs [call], which must fail with the close of [connection]. */
    private suspend fun failureOf(
        connection: CoreConnection,
        name: String,
        call: suspend () -> Any,
    ): Failure {
        val thrown =
            try {
                call()
                throw AssertionError("$name returned instead of failing with the close")
            } catch (closed: QuicCloseException) {
                closed
            }
        return Failure(name, thrown.end, thrown.circumstance, connection.state.value is ConnectionPhase.Closed)
    }

    private companion object {
        const val HELD = 8 * 1024
        val PARK = 100.milliseconds
        const val BEYOND_WINDOW = 4 * 1024 * 1024
        const val ROUNDS = 8
        const val ECHO = 4_096
    }
}
