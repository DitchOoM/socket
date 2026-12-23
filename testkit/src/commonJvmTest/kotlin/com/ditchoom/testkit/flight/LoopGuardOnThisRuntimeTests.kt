@file:OptIn(InternalIoApi::class)

package com.ditchoom.testkit.flight

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoops
import com.ditchoom.io.LoopGauge
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.channels.Selector
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.seconds

/** [guardLoops] on the runtime this runs on, a device's too, and the look Android has ([PlainLoopThreads]) wherever this runs. */
class LoopGuardOnThisRuntimeTests {
    /** What the guard is to find. Nobody waits for it: the test interrupts the thread. */
    private val sleeping = { Thread.sleep(600_000) }

    @Test
    fun aBodyThatBlocksNoLoopJustRuns() = assertEquals(7, runBlocking { guardLoops { 7 } })

    @Test
    fun aLoopThatSleepsFailsTheTest() = guarded("sleep", BlockingCall.Sleep, sleeping)

    @Test
    fun aLoopThatWaitsOnALatchFailsTheTest() = guarded("latch", BlockingCall.Park) { CountDownLatch(1).await() }

    @Test
    fun aLoopThatRunsBlockingFailsTheTest() = guarded("runBlocking", BlockingCall.RunBlocking) { runBlocking { awaitCancellation() } }

    @Test
    fun thePlainLookNamesTheCallAndTheStack() =
        withLoop("plain-sleep", sleeping) { thread ->
            while (thread.state != Thread.State.TIMED_WAITING) Thread.yield()
            val seen = PlainLoopThreads().blockedOf(listOf("plain-sleep", "no-such-loop")).single()
            assertEquals("plain-sleep", seen.loop)
            assertEquals(BlockingCall.Sleep, seen.call)
            assertEquals(true, seen.stack.any { "sleep" in it })
        }

    @Test
    fun thePlainLookLeavesALoopInItsPollerAlone() {
        Selector.open().use { selector ->
            val entered = CountDownLatch(1)
            withLoop("plain-poller", {
                entered.countDown()
                selector.select()
            }) { thread ->
                entered.await()
                while (thread.stackTrace.none { it.className.startsWith("sun.nio.ch.") }) Thread.yield()
                assertEquals(emptyList(), PlainLoopThreads().blockedOf(listOf("plain-poller")).map { it.toString() })
            }
        }
    }

    private fun guarded(
        what: String,
        expected: BlockingCall,
        block: () -> Unit,
    ) = withLoop("guarded-$what", block) {
        val failure =
            assertFailsWith<LoopBlockingError> { runBlocking { withTimeout(60.seconds) { guardLoops { awaitCancellation() } } } }
        assertEquals(listOf(expected), failure.found.filter { it.loop == "guarded-$what" }.map { it.call })
    }

    /** [body] while a thread named [name], listed as a loop, runs [block]; the thread has ended when this returns. */
    private fun withLoop(
        name: String,
        block: () -> Unit,
        body: (Thread) -> Unit,
    ) {
        val thread = Thread({ runCatching { block() } }, name).apply { isDaemon = true }
        val ticket =
            LateLoops.register(
                object : LoopGauge {
                    override val name: String = name

                    override fun passRunningFor(): Duration = ZERO

                    override fun passes(): Long = 0
                },
            )
        thread.start()
        try {
            body(thread)
        } finally {
            thread.interrupt()
            thread.join(30_000)
            ticket.stopped()
        }
    }
}
