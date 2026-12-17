package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.conn.CopySlots
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A read of the pool's count and the loops' copy slots is one value: when a loop makes a slot between the two reads, the read
 * is taken again, so the gates that subtract the cache from the pool's count never see the pool's side of a slot without the
 * cache's. The interleaving is forced: the slot is made exactly between the reads.
 */
class PoolRunsSnapshotTests {
    private val idle = CopySlots.Changes(begun = 4, ended = 4)

    @Test
    fun aSlotMadeBetweenTheReadsIsReadAgain() {
        var made = 0 // the loop's cache
        var pool = 100 // the pool's count, which holds the slots
        var changes = idle
        var reads = 0
        val value =
            PoolRuns.consistently(changes = { listOf(changes) }) {
                reads++
                val seenPool = pool
                if (reads == 1) {
                    // The loop thread makes a slot now: the run is taken from the pool, then entered in the table.
                    pool++
                    made++
                    changes = CopySlots.Changes(begun = changes.begun + 1, ended = changes.ended + 1)
                }
                seenPool to made
            }
        assertEquals(2, reads, "the first read straddled a change, so it was read again")
        assertEquals(101 to 1, value, "the pool and the cache are of the same moment")
    }

    @Test
    fun aSlotBeingMadeIsWaitedFor() {
        var changes = CopySlots.Changes(begun = 5, ended = 4)
        var reads = 0
        val value =
            PoolRuns.consistently(changes = { listOf(changes).also { if (reads >= 1) changes = CopySlots.Changes(5, 5) } }) { reads++ }
        assertEquals(1, value, "the read taken while a slot was in flight was dropped for the one after it ended")
    }
}
