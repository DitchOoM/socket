@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.io.loop

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A task handed to a loop again while it is still queued is not linked twice: the inbox links the task itself, so a task pushed
 * twice would link to itself and cut every task queued after it out of the chain (they never run, and the loop sleeps). The
 * loop here is never started: the test runs its turns, so the order is the test's, with no thread and no wait.
 */
class LoopTaskQueuedOnceTests {
    private class Counted : LoopTask() {
        var ran = 0
        var told = 0

        override fun run(loop: ChannelLoop) {
            ran++
        }

        override fun gone(end: LoopStopped) {
            told++
        }
    }

    @Test
    fun aTaskSubmittedTwiceWhileQueuedRunsOnceAndCutsOffNoTaskAfterIt() {
        val loop = ChannelLoop("queued-once-order")
        val before = Counted()
        val reused = Counted()
        val after = Counted()
        loop.submit(before)
        loop.submit(reused)
        loop.submit(reused)
        loop.submit(after)
        assertEquals(3, loop.port.runWork(), "the reused task was queued once however often it was submitted")
        assertEquals(1, before.ran)
        assertEquals(1, reused.ran)
        assertEquals(1, after.ran, "a task queued after the reused one's second submit was cut out of the inbox")
    }

    @Test
    fun aTaskSubmittedAgainOnceItRanRunsAgain() {
        val loop = ChannelLoop("queued-once-rerun")
        val reused = Counted()
        loop.submit(reused)
        assertEquals(1, loop.port.runWork())
        loop.submit(reused)
        assertEquals(1, loop.port.runWork(), "a submit made after the run was dropped")
        assertEquals(2, reused.ran)
    }

    @Test
    fun aTaskARefusedSubmitLeftIsToldEachTimeItIsSubmitted() {
        val loop = ChannelLoop("queued-once-refused")
        val reused = Counted()
        loop.port.stop(LoopStopped(IllegalStateException("stopped for the test")))
        loop.submit(reused)
        loop.submit(reused)
        assertEquals(2, reused.told, "a refused submit kept the task marked as queued")
        assertEquals(0, reused.ran)
    }
}
