@file:OptIn(InternalIoApi::class)

package com.ditchoom.testkit.flight

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoops
import com.ditchoom.io.LoopGauge
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO

/**
 * Blocking work on a loop's thread fails the test, with the loop's name and the stack where it waited, instead of hanging
 * somewhere else. The loop here is a thread the library would list ([LateLoops.register]) that a test makes block in each call.
 */
class LoopGuardTests {
    @Test
    fun aLoopThatSleepsOnItsThreadFailsTheTestWithItsNameAndStack() =
        blockedBy("Thread.sleep", BlockingCall.Sleep) { Thread.sleep(600_000) }

    @Test
    fun aLoopThatWaitsOnALatchFailsTheTest() =
        blockedBy("latch", BlockingCall.Park) {
            CountDownLatch(1).await()
        }

    @Test
    fun aLoopThatRunsBlockingFailsTheTest() = blockedBy("runBlocking", BlockingCall.RunBlocking) { runBlocking { awaitCancellation() } }

    @Test
    fun aLoopThatWaitsOnAMonitorAnotherThreadHoldsFailsTheTest() {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val monitor = Any()
        val holder =
            Thread {
                synchronized(monitor) {
                    held.countDown()
                    release.await()
                }
            }.apply { isDaemon = true }
        holder.start()
        held.await()
        try {
            blockedBy("monitor", BlockingCall.Monitor) { synchronized(monitor) { } }
        } finally {
            release.countDown()
        }
    }

    @Test
    fun aLoopWaitingInItsPollerIsIdleNotBlocked() {
        val poll = listOf("java.lang.Thread.sleep(Thread.java)", "com.ditchoom.io.loop.SelectorPoller.await(SelectorPoller.kt:40)")
        assertNull(blockingCallOf(Thread.State.TIMED_WAITING, poll))
        assertNull(blockingCallOf(Thread.State.RUNNABLE, listOf("sun.nio.ch.KQueue.poll(Native Method)", "x.Loop.run")))
        assertNull(blockingCallOf(Thread.State.RUNNABLE, listOf("x.Loop.run")))
    }

    @Test
    fun aLiftedGuardLetsAnIntendedBlockPass() {
        val release = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val (loop, ticket) =
            loopThread("lifted-loop") {
                gate.countDown()
                release.await()
            }
        try {
            runBlocking {
                guardLoops {
                    unguardedLoops("this test blocks a loop on purpose") {
                        loop.start()
                        assertTrue(gate.await(10, TimeUnit.SECONDS))
                        // Parked and listed while the guard is lifted: releasing it ends the body with nothing found.
                        release.countDown()
                    }
                }
            }
        } finally {
            release.countDown()
            ticket.stopped()
        }
    }

    private fun blockedBy(
        what: String,
        expected: BlockingCall,
        block: () -> Unit,
    ) {
        val name = "red-loop-$what"
        val ticket = registered(name, block)
        try {
            val failure = assertFailsWith<LoopBlockingError> { runBlocking { guardLoops { awaitCancellation() } } }
            val seen = failure.found.single { it.loop == name }
            assertEquals(expected, seen.call, "what $what was seen as")
            assertTrue(failure.message!!.contains(name), "the failure names the loop")
            assertTrue(seen.stack.isNotEmpty(), "the failure carries the stack")
        } finally {
            ticket.stopped()
        }
    }

    private fun loopThread(
        name: String,
        block: () -> Unit,
    ): Pair<Thread, com.ditchoom.io.GaugeTicket> {
        val thread = Thread({ runCatching { block() } }, name).apply { isDaemon = true }
        val ticket =
            LateLoops.register(
                object : LoopGauge {
                    override val name: String = name

                    override fun passRunningFor(): Duration = ZERO

                    override fun passes(): Long = 0
                },
            )
        return thread to ticket
    }

    private fun registered(
        name: String,
        block: () -> Unit,
    ): com.ditchoom.io.GaugeTicket {
        val (thread, ticket) = loopThread(name, block)
        thread.start()
        return ticket
    }
}
