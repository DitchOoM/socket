package com.ditchoom.quic.quiche.core.observe

import kotlin.test.Test
import kotlin.test.assertEquals

class LoopLoadTests {
    private val window = LoopCounts.LOAD_WINDOW_NANOS

    private var clock = 0L

    private fun LoopCounts.cycle(
        pass: Long,
        wait: Long,
    ) {
        timedPass(pass)
        clock += pass + wait
        timedWait(wait, clock)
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

    @Test
    fun aWindowThatSpansAGapIsNumberedAsTheWindowsOfTheGap() {
        val counts = LoopCounts()
        repeat(10) { counts.cycle(window / 10, 0L) }
        val before = counts.load.window()
        counts.cycle(window / 100, window * 5)
        assertEquals(before.number + 5, counts.load.window().number)
    }

    @Test
    fun aReaderAfterAGapReadsTheIdleWindowTheLoopWouldCloseWithoutWaitingForItsWake() {
        val counts = LoopCounts()
        repeat(10) { counts.cycle(window / 10, 0L) }
        val closed = counts.load.window()
        assertEquals(1_000, closed.busyPermille)
        assertEquals(closed, counts.load.window(clock + LoopLoad.STALE_NANOS - 1), "a loop has until the bound to close the next")
        val idle = counts.load.window(clock + 3 * window + 5)
        assertEquals(0, idle.busyPermille)
        assertEquals(0, idle.sustainedBusyPermille)
        assertEquals(0, idle.handlerPermille)
        assertEquals(closed.number + 3, idle.number)
        // The wake that closes it numbers it alike.
        counts.cycle(window / 100, 3 * window + 5 - window / 100)
        assertEquals(idle.number, counts.load.window().number)
        assertEquals(counts.load.window(), counts.load.window(LoopLoad.JUST_RAN), "a reader inside a pass reads the window as it is")
    }
}
