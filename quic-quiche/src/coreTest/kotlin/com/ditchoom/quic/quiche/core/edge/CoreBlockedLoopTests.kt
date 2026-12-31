@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.LoopBlockedError
import com.ditchoom.testkit.flight.failOnBlocking
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.BlockedLoop
import com.ditchoom.trace.FlightEvidence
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

private val realClock = RealClock(RealTime.ToConvert)

/** A step that blocks its loop's thread is named: its connection, its code, and for how long; as it returns, or while it never does. */
class CoreBlockedLoopTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack, handlerStallBound = BOUND)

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
            withCoreEchoServer(realClock) { server ->
                val c = connectCore(realClock, server.port, loops = loops).connection.public()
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
            withCoreEchoServer(realClock) { server ->
                val c = connectCore(realClock, server.port, loops = loops).connection.public()
                failOnBlocking { withContext(c.dispatcher) { delay(BOUND * 3) } }
            }
        }

    @Test
    fun aHandlerThatNeverReturnsIsNamedByItsStreamWhileItStillBlocks() =
        recordedBlocking {
            val blocked = AtomicInt(1)
            val stream = CompletableDeferred<Long>()
            withCoreServer(
                realClock,
                config = ServerConfig(handlers = HandlerChoice.ConnectionLoop, handlerStallBound = BOUND, clocks = realClock.clocks),
                onConnection = { core ->
                    core.public().acceptEachStream {
                        stream.complete(this.id.id)
                        while (blocked.load() == 1) Unit
                    }
                },
            ) { server ->
                try {
                    val c = connectCore(realClock, server.port, loops = loops).connection.public()
                    val s = c.open().getOrElse { fail("$it") }
                    launch { s.send.closeWrite() }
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
