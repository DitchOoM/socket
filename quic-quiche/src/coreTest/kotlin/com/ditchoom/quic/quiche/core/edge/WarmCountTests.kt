package com.ditchoom.quic.quiche.core.edge

import kotlin.test.Test
import kotlin.test.assertEquals

class WarmCountTests {
    @Test
    fun aSlowReaderGivenTheTransferInFewLargeReadsStillTakesTheSnapshotAfterTheWarmUpBytes() {
        var snapshots = 0
        val count = WarmCount(WARM_BYTES) { ++snapshots }
        // A reader that fell behind: quiche hands it whatever the stream window held, 8 MiB at a time.
        count.onRead(HALF)
        count.onRead(HALF)
        assertEquals(1, count.from, "the snapshot is taken once, at the read that crosses the warm-up")
        assertEquals(1, count.readsPastWarmUp)
        assertEquals(2, count.reads)
    }

    @Test
    fun smallReadsTakeTheSnapshotAtTheReadThatCrossesTheWarmUpBytes() {
        var snapshots = 0
        val count = WarmCount(WARM_BYTES) { ++snapshots }
        repeat(1_500) { count.onRead(KIB) }
        assertEquals(1, count.from)
        assertEquals(1, snapshots)
        assertEquals(500, count.readsPastWarmUp)
    }

    private companion object {
        const val KIB = 1024
        const val WARM_BYTES = 1_000L * KIB
        const val HALF = 8 * 1024 * KIB
    }
}
