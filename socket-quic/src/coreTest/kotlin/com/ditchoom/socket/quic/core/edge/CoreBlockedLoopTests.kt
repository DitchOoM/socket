@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.demux.ServerConfig
import com.ditchoom.socket.quic.core.demux.withCoreEchoServer
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.sched.HandlerChoice
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.testkit.flight.LoopBlockedError
import com.ditchoom.socket.testkit.flight.failOnBlocking
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.trace.BlockedLoop
import com.ditchoom.socket.trace.FlightEvidence
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** A step that blocks its loop's thread is named: its connection, its code, and for how long; as it returns, or while it never does. */
class CoreBlockedLoopTests {
    private val loops = LoopSet(1, stack = testNetStack, handlerStallBound = BOUND)

    @AfterTest
    fun closeLoops() = loops.close()

    /** Holds the thread, as a blocking call does. */
    private fun block(time: Duration) {
        val since = TimeSource.Monotonic.markNow()
        while (since.elapsedNow() < time) Unit
    }

    @Test
    fun aBlockOnTheDispatcherThatHeldItsLoopFailsTheTestThatAskedForNone() =
        recordedBlocking {
            withCoreEchoServer { server ->
                val c = connectCore(server.port, loops = loops).connection.public()
                val raised = assertFailsWith<LoopBlockedError> { failOnBlocking { withContext(c.dispatcher) { block(BOUND * 2) } } }
                val blocked = raised.blocked.single()
                assertEquals(c.identity.session.hex, blocked.connection)
                assertTrue(blocked.loop.startsWith(LOOP_THREAD) && "dispatcher" in blocked.code, "$blocked")
                assertTrue(blocked.held >= BOUND, "$blocked")
            }
        }

    @Test
    fun stepsThatPauseFailNothing() =
        recordedBlocking {
            withCoreEchoServer { server ->
                val c = connectCore(server.port, loops = loops).connection.public()
                failOnBlocking { withContext(c.dispatcher) { delay(BOUND * 3) } }
            }
        }

    @Test
    fun aHandlerThatNeverReturnsIsNamedByItsStreamWhileItStillBlocks() =
        recordedBlocking {
            val blocked = AtomicInt(1)
            val stream = CompletableDeferred<Long>()
            withCoreServer(
                config = ServerConfig(handlers = HandlerChoice.ConnectionLoop, handlerStallBound = BOUND),
                onConnection = { core ->
                    core.public().handleStreams {
                        stream.complete(it.id.id)
                        while (blocked.load() == 1) Unit
                    }
                },
            ) { server ->
                try {
                    val c = connectCore(server.port, loops = loops).connection.public()
                    val s = c.openStream().getOrElse { fail("$it") }
                    launch { s.send.finish() }
                    val id = stream.await()
                    assertTrue(
                        eventually(10.seconds) { seen().any { it.code == "the handler of stream $id" && it.held >= BOUND } },
                        "${seen()}",
                    )
                } finally {
                    blocked.store(0)
                }
            }
        }

    private fun seen(): List<BlockedLoop> = FlightEvidence.kept().filterIsInstance<BlockedLoop>()

    private companion object {
        val BOUND = 100.milliseconds
    }
}
