@file:OptIn(InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.bytes
import com.ditchoom.tcp.AdaptiveReadSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The policy is a function of the sizes of the reads before: each row is a read size in bytes and the room the NEXT read gets, in KiB. */
class AdaptiveReadSizeTest {
    private fun run(
        floorKiB: Int,
        vararg rows: Pair<Int, Int>,
    ) {
        val policy = AdaptiveReadSize(floorKiB.KiB)
        var step = 0
        for ((read, nextKiB) in rows) {
            policy.observe(read)
            assertEquals(nextKiB.KiB, policy.size, "after read #${++step} of $read B")
        }
    }

    @Test
    fun aFilledReadDoublesTheNextUpToTheCeiling() = run(64, 65_536 to 128, 131_072 to 128, 131_072 to 128)

    @Test
    fun theMessageThatSplitsAcrossTheFloorIsOneReadOnceTheRoomGrew() =
        // 65 600 B: 65 536 B fills 64 KiB, so the room doubles; the next 65 600 B fits and, being over half the room, holds it.
        run(64, 65_536 to 128, 64 to 128, 65_600 to 128, 65_600 to 128, 65_600 to 128)

    @Test
    fun smallReadsAtTheFloorChangeNothing() = run(64, 64 to 64, 100 to 64, 1 to 64, 65_535 to 64)

    @Test
    fun fourSmallReadsInARowHalveTheRoomOnlyAfterTheFourth() = run(64, 65_536 to 128, 100 to 128, 100 to 128, 100 to 128, 100 to 64)

    @Test
    fun aReadOfAtLeastHalfTheRoomBreaksTheRunOfSmallOnes() =
        run(
            64,
            65_536 to 128,
            100 to 128,
            100 to 128,
            100 to 128,
            65_536 to 128,
            100 to 128,
            100 to 128,
            100 to 128,
            100 to 64,
        )

    @Test
    fun aBurstDecaysToTheFloorAndStaysThere() = run(64, 65_536 to 128, 1 to 128, 1 to 128, 1 to 128, 1 to 64, 1 to 64, 65_536 to 128)

    @Test
    fun aHeaderThenABodyKeepsTheRoomBetweenMessages() =
        // The serial pattern: a 64 B header read, then the 65 600 B body whole: one small read between big ones never runs to four.
        run(64, 65_536 to 128, 64 to 128, 65_600 to 128, 64 to 128, 65_600 to 128, 64 to 128, 65_600 to 128, 64 to 128, 65_600 to 128)

    @Test
    fun aFilledReadResetsTheRunOfSmallOnes() =
        run(
            64,
            65_536 to 128,
            100 to 128,
            100 to 128,
            100 to 128,
            131_072 to 128,
            100 to 128,
            100 to 128,
            100 to 128,
            100 to 64,
        )

    @Test
    fun aFloorAndCeilingAreHonoured() {
        val policy = AdaptiveReadSize(16.KiB, 24.KiB)
        policy.observe(16.KiB.inWholeBytes.toInt())
        assertEquals(24.KiB, policy.size)
        repeat(4) { policy.observe(1) }
        assertEquals(16.KiB, policy.size)
    }

    @Test
    fun theDefaultCeilingIsTwiceTheFloor() {
        val policy = AdaptiveReadSize(64.KiB)
        assertEquals(128.KiB, policy.ceiling)
        assertEquals(64.KiB, policy.floor)
        assertEquals(64.KiB, policy.size)
    }

    @Test
    fun aCeilingBelowTheFloorIsRefused() {
        assertFailsWith<IllegalArgumentException> { AdaptiveReadSize(64.KiB, 32.KiB) }
        assertFailsWith<IllegalArgumentException> { AdaptiveReadSize(0.bytes) }
    }
}
