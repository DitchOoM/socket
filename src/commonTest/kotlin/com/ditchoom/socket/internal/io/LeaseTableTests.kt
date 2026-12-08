package com.ditchoom.socket.internal.io

import com.ditchoom.buffer.ReadBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How many slots a [LeaseTable] holds: about as many as blocks ran at once, however the links spread over its stripes. */
class LeaseTableTests {
    private fun LeaseTable.lendOn(stripe: Int): Long = lend(ReadBuffer.EMPTY_BUFFER, stripe)

    @Test
    fun aBlockOnEveryStripeTakesEachStripesFirstSlotsOnly() {
        val table = LeaseTable(firstSlots = 16)
        repeat(STRIPES) { table.end(table.lendOn(table.stripe())) }
        assertEquals(STRIPES * 16, table.slotCount())
    }

    @Test
    fun aThousandBlocksAtOnceOnEveryStripeAreAllLent() {
        val table = LeaseTable(firstSlots = 16)
        val out = List(STRIPES * 1_000) { table.lendOn(table.stripe()) }
        assertTrue(out.all(table::isOpen))
        assertEquals(out.size, out.toSet().size)
        assertTrue(table.slotCount() <= out.size * 2, "${table.slotCount()} slots for ${out.size} blocks")
        out.forEach(table::end)
        assertTrue(out.none(table::isOpen))
    }

    @Test
    fun theSlotsOfEndedBlocksAreLentAgain() {
        val table = LeaseTable(firstSlots = 16)
        repeat(10) { List(100) { table.lendOn(0) }.forEach(table::end) }
        assertEquals(128, table.slotCount())
    }

    private companion object {
        const val STRIPES = 16
    }
}
