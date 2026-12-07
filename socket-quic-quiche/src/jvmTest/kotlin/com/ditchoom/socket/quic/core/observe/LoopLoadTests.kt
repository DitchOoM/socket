package com.ditchoom.socket.quic.core.observe

import kotlin.test.Test
import kotlin.test.assertEquals

class LoopLoadTests {
    private val window = LoopCounts.LOAD_WINDOW_NANOS

    private fun LoopCounts.cycle(
        pass: Long,
        wait: Long,
    ) {
        timedPass(pass)
        timedWait(wait)
    }

    @Test
    fun nothingIsPublishedBeforeAWindowCloses() {
        val counts = LoopCounts()
        counts.cycle(window / 2, window / 2 - 1)
        assertEquals(0, counts.load.busyPermille())
    }

    @Test
    fun aClosedWindowPublishesItsShareInPassesPerMille() {
        val counts = LoopCounts()
        repeat(5) { counts.cycle(window / 10, window / 10) }
        assertEquals(500, counts.load.busyPermille())
    }

    @Test
    fun aLongWaitClosesTheWindowAsIdle() {
        val counts = LoopCounts()
        repeat(10) { counts.cycle(window / 10, 0L) }
        assertEquals(1_000, counts.load.busyPermille())
        counts.cycle(window / 100, window * 10)
        assertEquals(0, counts.load.busyPermille())
    }
}
