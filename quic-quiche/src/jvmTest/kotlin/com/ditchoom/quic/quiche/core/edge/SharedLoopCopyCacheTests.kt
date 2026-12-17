package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.quiche.core.conn.CopySlot
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.loop.DatagramClass
import com.ditchoom.quic.quiche.core.loop.Loops
import com.ditchoom.quic.quiche.core.loop.Placement
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A process's shared client loop keeps the copy slots it made on use ([LoopMemory.COPY_CAP] at most, each a pool run) for as
 * long as it lives, so that a burst of datagrams that arrives while a caller is inside never allocates again. They are the
 * loop's own memory, bounded and not a connection's: a connection ends and the slots stay. The runs-out count every pool gate reads
 * ([PoolRuns.out]) therefore leaves them out and counts what a connection or a fixture left, and the pool's own count
 * ([PoolRuns.rawOut]) has them: a CI class that ended with 313 more runs out than it began with, none of which came back in a minute,
 * was a burst that grew the shared loops' slots.
 */
class SharedLoopCopyCacheTests {
    @Test
    fun copySlotsASharedLoopMadeOnUseAreTheLoopsAndNotCountedAsLeftOut() = madeOnUseAreTheLoops(grownBefore = 0)

    /** An earlier test of the same JVM grew the cache: the count is the same, whatever ran before. */
    @Test
    fun copySlotsAreCountedExactlyAfterAnEarlierTestGrewTheCache() = madeOnUseAreTheLoops(grownBefore = 37)

    private fun madeOnUseAreTheLoops(grownBefore: Int) =
        recordedBlocking {
            val placed =
                OnSetupLane.run {
                    loopsFor(Loops.Shared, DatagramClass.Jumbo).place(BufferPool.io, quicheApi) as Placement.Placed
                }
            try {
                val slots = placed.running.shared.slots
                // What an earlier test did: slots made on use, given back, free.
                List(LoopMemory.COPY_SLOTS + grownBefore) { slots.take() as CopySlot }.forEach(slots::give)
                val before = PoolRuns.snapshot()
                val madeBefore = slots.madeOnUse()
                // The shared loop lives as long as the JVM: slots an earlier test made on use are free and are taken first, so
                // exactly MADE slots are made past the loop's own and those already made; every one is given back, as a connection's copy is.
                val held = LoopMemory.COPY_SLOTS + madeBefore
                val taken = List(held + MADE) { slots.take() as CopySlot }
                taken.forEach(slots::give)
                assertEquals(
                    MADE,
                    slots.madeOnUse() - madeBefore,
                    "slots made past the loop's own ${LoopMemory.COPY_SLOTS} and the $madeBefore already made on use",
                )
                // One value: the pool's count and the loops' cache read together. Other code in the JVM takes and gives runs at the
                // same time, so a difference of two pool counts says nothing about these slots; what is theirs is the cache's share of
                // one count, which the pool's own count has and the gates' does not.
                val after = PoolRuns.snapshot()
                val kept = after.cache.values.sum() - before.cache.values.sum()
                assertEquals(MADE, kept, "the loop keeps what it made after they are given back: ${after.cache} after ${before.cache}")
                after.cache.forEach { (name, runs) ->
                    assertTrue(
                        after.raw.getValue(name) >= runs,
                        "the pool counts ${after.raw[name]} runs out in $name, fewer than the loops' $runs",
                    )
                    assertEquals(
                        after.raw.getValue(name) - runs,
                        after.out().getValue(name),
                        "the gates' count of $name leaves the cache out",
                    )
                }
            } finally {
                placed.running.loop.seatGivenBack()
            }
        }

    private companion object {
        const val MADE = 40
    }
}
