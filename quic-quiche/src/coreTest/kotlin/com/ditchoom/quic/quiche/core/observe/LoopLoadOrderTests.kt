package com.ditchoom.quic.quiche.core.observe

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [LoopLoad] is read on any thread while the loop's thread publishes: a window and the time it closed are two words, stored
 * time first and loaded window first. These force every interleaving of one publish with one read, in the order the class
 * uses and in the reverse, and name the interleaving the reverse breaks: a reader that sees the window just closed with the
 * time of one closed long ago takes it for stale and reads an idle window in its place.
 */
class LoopLoadOrderTests {
    /** The first window closed at [CLOSED_AT]; a reader at [READ_AT] is within [LoopLoad.STALE_NANOS] of it, and of no earlier time. */
    private val closed = LoopWindow.of(1, 1_000, 1_000)

    private enum class Step { StoreTime, StoreWindow, LoadWindow, LoadTime }

    /** Every order of the four steps that keeps the publisher's two in its order and the reader's two in theirs. */
    private fun interleavings(
        publisher: List<Step>,
        reader: List<Step>,
    ): List<List<Step>> {
        if (publisher.isEmpty()) return listOf(reader)
        if (reader.isEmpty()) return listOf(publisher)
        return interleavings(publisher.drop(1), reader).map { listOf(publisher.first()) + it } +
            interleavings(publisher, reader.drop(1)).map { listOf(reader.first()) + it }
    }

    /** Runs [order] on a fresh load, answering what the reader read. */
    private fun run(order: List<Step>): LoopWindow {
        val load = LoopLoad()
        var loadedWindow = LoopWindow.NONE
        var loadedAt = 0L
        for (step in order) {
            when (step) {
                Step.StoreTime -> load.storeClosedAt(CLOSED_AT)
                Step.StoreWindow -> load.storeWindow(closed)
                Step.LoadWindow -> loadedWindow = load.loadWindow()
                Step.LoadTime -> loadedAt = load.loadClosedAt()
            }
        }
        return LoopLoad.aged(loadedWindow, loadedAt, READ_AT)
    }

    private val reader = listOf(Step.LoadWindow, Step.LoadTime)

    @Test
    fun theOrderThePublisherUsesNeverShowsTheWindowJustClosedAsStale() {
        val orders = interleavings(listOf(Step.StoreTime, Step.StoreWindow), reader)
        assertEquals(6, orders.size)
        for (order in orders) {
            val read = run(order)
            val fine = read == LoopWindow.NONE || read == closed
            assertTrue(fine, "$order read a window that is neither none nor the one closed: ${read.packed}")
        }
    }

    @Test
    fun theReverseOrderShowsTheWindowJustClosedAsStaleInAnInterleavingTheChecksFind() {
        val orders = interleavings(listOf(Step.StoreWindow, Step.StoreTime), reader)
        val broken = orders.filter { run(it) != LoopWindow.NONE && run(it) != closed }
        assertEquals(1, broken.size, "exactly one of the six reads the new window with the old time")
        // The window loaded is the new one, the time loaded is the one before it: window, then the publisher's two, then time.
        assertEquals(listOf(Step.StoreWindow, Step.LoadWindow, Step.LoadTime, Step.StoreTime), broken.single())
        assertEquals(0, run(broken.single()).busyPermille, "an idle window stood in for the one just closed")
    }

    private companion object {
        const val CLOSED_AT = 100_000_000L
        const val READ_AT = CLOSED_AT + 15_000_000L
    }
}
