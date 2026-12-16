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
    fun copySlotsASharedLoopMadeOnUseAreTheLoopsAndNotCountedAsLeftOut() =
        recordedBlocking {
            val placed =
                OnSetupLane.run {
                    loopsFor(Loops.Shared, DatagramClass.Jumbo).place(BufferPool.io, quicheApi) as Placement.Placed
                }
            try {
                val slots = placed.running.shared.slots
                val gateBefore = PoolRuns.out()
                val poolBefore = PoolRuns.rawOut()
                val madeBefore = slots.madeOnUse()
                // Past the loop's own slots, so each further one is made on use; every one is given back, as a connection's copy is.
                val taken = List(LoopMemory.COPY_SLOTS + MADE) { slots.take() as CopySlot }
                taken.forEach(slots::give)
                assertEquals(MADE, slots.madeOnUse() - madeBefore, "slots made past the loop's own ${LoopMemory.COPY_SLOTS}")
                assertTrue(
                    PoolRuns.rawOut() - poolBefore >= MADE,
                    "the loop keeps what it made after they are given back: the pool counts ${PoolRuns.rawOut() - poolBefore} more runs out",
                )
                assertEquals(
                    gateBefore,
                    PoolRuns.out(),
                    "the gates' count of runs left out has changed by the loop's own cache: ${PoolRuns.describe()}",
                )
            } finally {
                placed.running.loop.seatGivenBack()
            }
        }

    private companion object {
        const val MADE = 40
    }
}
