@file:OptIn(InternalDatagramLoopApi::class)

package com.ditchoom.socket.udp

import java.util.IdentityHashMap
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * How [DatagramEventLoopGroup.hold] ranks its loops. A loop's holders and whether its thread runs change on other threads while a
 * placement is ranking them; `sortedWith` over a comparator that reads them live is then handed an inconsistent order, and on a list
 * of 32 or more (a machine with 32 or more cores, one loop per core) `TimSort` throws "Comparison method violates its general
 * contract!" out of `hold`, which is out of the placement of a QUIC connection. The loads are therefore read once per loop, before
 * anything is compared. No thread is involved here: the loads are made to change on every read, which is what another thread's
 * `hold` and `release` do between two comparisons.
 */
class DatagramEventLoopRankingTests {
    private val loopCount = 64

    /** A load that is different on every read of any loop, as if other threads held and released between the reads. */
    private class ChangingLoads {
        var reads = 0
            private set
        val firstRead = IdentityHashMap<DatagramEventLoop, LoopLoad>()

        fun read(loop: DatagramEventLoop): LoopLoad {
            reads++
            val load = LoopLoad(holders = (reads * 37) % 5, running = reads % 3 == 0)
            firstRead.putIfAbsent(loop, load)
            return load
        }
    }

    @Test
    fun everyLoopsLoadIsReadOnceNoMatterHowManyComparisonsFollow() {
        val group = DatagramEventLoopGroup(size = loopCount, namePrefix = "ranking-test")
        val loads = ChangingLoads()
        group.ranked(loads::read)
        assertEquals(loopCount, loads.reads, "each of the $loopCount loops is read once, not once per comparison")
    }

    @Test
    fun theRankingFollowsTheLoadsAsTheyWereRead() {
        val group = DatagramEventLoopGroup(size = loopCount, namePrefix = "ranking-test")
        val loads = ChangingLoads()
        val ranked = group.ranked(loads::read)
        val want =
            group.loops.withIndex().sortedWith(
                compareBy(
                    { loads.firstRead.getValue(it.value).holders },
                    { if (loads.firstRead.getValue(it.value).running) 0 else 1 },
                    { it.index },
                ),
            )
        assertEquals(want.map { it.index }, ranked.map { it.index })
    }
}
