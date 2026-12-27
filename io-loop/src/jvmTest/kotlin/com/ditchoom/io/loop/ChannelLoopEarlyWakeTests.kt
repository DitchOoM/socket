package com.ditchoom.io.loop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A selector may end a timed wait before its deadline (Windows: a timer tick early), so a loop that wakes has not yet reached the
 * deadline it slept for. The loop runs a deadline when its own clock has reached it: here the clock is held short of the deadline while
 * the loop's waits end and it passes again and again, and then moved to it.
 */
class ChannelLoopEarlyWakeTests {
    @Test
    fun aDeadlineDoesNotRunWhileTheLoopsClockIsShortOfItHoweverOftenItsWaitsEndAndItRunsWhenTheClockReachesIt() {
        val held = AtomicLong(1_000L)
        val loop = ChannelLoop("early-wake-loop", LoopClock { held.get() }).also { it.start() }
        val fired = CountDownLatch(1)
        val firedAt = AtomicLong(-1L)
        loop.port.arm(Nanos(DUE)) {
            firedAt.set(held.get())
            fired.countDown()
        }
        // Each wait of the loop ends by itself, a millisecond after it began, with the clock short of the deadline: three more passes.
        val passes = loop.port.passesBegun()
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (loop.port.passesBegun() < passes + 3 && System.nanoTime() < until) Thread.yield()
        assertTrue(loop.port.passesBegun() >= passes + 3, "the loop's waits ended without its clock moving")
        assertEquals(-1L, firedAt.get(), "the deadline ran before the loop's clock reached it")
        held.set(DUE)
        loop.port.poke()
        assertTrue(fired.await(10, TimeUnit.SECONDS), "the deadline ran once the clock reached it")
        assertEquals(DUE, firedAt.get())
    }

    private companion object {
        /** A millisecond after the held clock's start: the wait is the shortest the selector counts. */
        const val DUE = 1_000_000L + 1_000L
    }
}
