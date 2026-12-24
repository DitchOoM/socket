package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicStreamId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the list of handed reads costs and keeps, however many streams pass behind one read whose block lasts. */
class HandedReadsTests {
    /** A stream's real hold, its bytes in a block's hand from the start. */
    private class Read(
        id: Long,
    ) {
        private val hold = HoldModel()
        val listed = HandedRead(QuicStreamId(id), hold)

        init {
            hold.holds(1)
            hold.lendsToBlock()
        }

        fun blockReturns() = hold.blockReturns(1)
    }

    private val handed = HandedReads()

    private fun inHand(id: Long) = Read(id).also { handed.add(it.listed) }

    @Test
    fun aReadThatLeavesWithItsStreamIsNotKeptBehindALongOne() {
        val long = inHand(0)
        for (n in 1L..STREAMS) {
            val read = inHand(n)
            read.blockReturns()
            handed.left(read.listed)
            assertEquals(1, handed.held(), "listed after stream $n")
        }
        assertEquals(setOf(long.listed.stream), handed.atEnd().streams())
    }

    @Test
    fun aReadWhoseBlockOutlivedItsStreamGoesAsOthersCome() {
        inHand(0)
        var most = 0
        for (n in 1L..STREAMS) {
            val read = inHand(n)
            // The stream has no reader while the block still runs; the block returns, and nothing is told.
            handed.left(read.listed)
            read.blockReturns()
            most = maxOf(most, handed.held())
        }
        assertTrue(most <= 4, "listed at most: $most")
    }

    /** Every lend looks at two, taken or not: so it takes out two of many taken ones, and is half the list away from the farthest. */
    @Test
    fun listingAReadLooksAtTwoOthers() {
        val reads = List(MANY) { inHand(it.toLong()) }
        val again = reads.last()
        repeat(MANY) { handed.add(again.listed) }
        assertEquals(MANY, handed.held(), "one read is listed once, however often it lends")

        reads[MANY / 3].blockReturns()
        var lends = 0
        while (handed.held() == MANY) {
            handed.add(again.listed)
            lends++
        }
        assertTrue(lends <= MANY / 2, "a taken read among $MANY was found after $lends lends")

        for (read in reads) if (read !== again) read.blockReturns()
        val before = handed.held()
        handed.add(again.listed)
        assertTrue(handed.held() in before - 2..before - 1, "one lend took ${before - handed.held()} out")
    }

    @Test
    fun readsThatLeaveFromAnywhereLeaveTheOthersListed() {
        val reads = List(MANY) { inHand(it.toLong()) }
        val gone = reads.filterIndexed { n, _ -> n % 3 == 0 || n == MANY - 1 }.toSet()
        for (read in gone) {
            read.blockReturns()
            handed.left(read.listed)
            handed.left(read.listed)
        }
        assertEquals(MANY - gone.size, handed.held())
        assertEquals((reads - gone).map { it.listed.stream }.toSet(), handed.atEnd().streams())
        assertEquals(0, handed.held())
    }

    @Test
    fun aReadThatLeftIsListedAgainWhenItLendsAgain() {
        val other = inHand(0)
        val read = inHand(1)
        read.blockReturns()
        handed.left(read.listed)
        assertEquals(1, handed.held())
        handed.add(read.listed)
        assertEquals(2, handed.held())
        assertEquals(setOf(other.listed.stream), handed.atEnd().streams(), "in its caller's hand at the end")
    }

    private companion object {
        const val STREAMS = 10_000L
        const val MANY = 1_000
    }
}
