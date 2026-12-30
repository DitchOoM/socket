package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What a connection's end holds for its readers: lent in order, in copies that follow what the reads use, and left where it is. */
class RestedTests {
    private fun piece(
        size: Int,
        first: Int = 0,
    ): Rested {
        val from = BufferFactory.Default.allocate((size + 3).bytes)
        repeat(size + 3) { from.writeByte((first + it - 2).toByte()) }
        return Rested.of(from, 2, size)
    }

    /** The bytes of [sizes], each piece going on where the one before it ends. */
    private fun rested(vararg sizes: Int): RestedRun {
        val run = RestedRun()
        var first = 0
        for (size in sizes) {
            run.add(piece(size, first))
            first += size
        }
        return run
    }

    private fun PlatformBuffer.next(count: Int): List<Byte> = List(count) { readByte() }

    private fun bytes(range: IntRange): List<Byte> = range.map { it.toByte() }

    @Test
    fun aLendIsACopyOfTheNextBytesAndWhatIsLeftIsLentAgain() {
        val rested = rested(100)
        val first = rested.lend(1, BufferFactory.Default)
        assertEquals(bytes(0..29), first.next(30))
        rested.back(first.remaining())
        assertEquals(70, rested.remaining)
        assertEquals(bytes(30..99), rested.lend(1, BufferFactory.Default).next(70))
        rested.back(0)
        assertEquals(0, rested.remaining)
    }

    @Test
    fun aReaderOfSmallStepsIsLentLittleAndOneThatNeedsMoreIsLentThatMuch() {
        val rested = rested(BIG)
        var copied = 0L
        while (rested.remaining > BIG / 2) {
            val lent = rested.lend(1, BufferFactory.Default)
            copied += lent.remaining()
            rested.back(lent.remaining() - STEP)
        }
        assertTrue(copied <= 4L * BIG, "$copied bytes copied to read ${BIG / 2}")
        assertTrue(rested.lend(NEED, BufferFactory.Default).remaining() >= NEED)
    }

    @Test
    fun aReaderThatUsesNothingIsShownMoreEachTimeUntilItSeesAll() {
        val rested = rested(BIG)
        repeat(20) { rested.back(rested.lend(1, BufferFactory.Default).remaining() - STEP) }
        var shown = 0
        var asks = 0
        while (shown < rested.remaining) {
            shown = rested.lend(1, BufferFactory.Default).remaining()
            rested.back(shown)
            asks++
            assertTrue(asks < 10, "$shown of ${rested.remaining} after $asks reads")
        }
    }

    private fun held(end: HeldEnd = HeldEnd.Finished) = HeldStream(rested(10, 5), end, BufferFactory.Default)

    @Test
    fun oneReadAtATimeHasTheNextBytes() {
        val held = held()
        val lent = assertIs<HeldTake.Bytes>(held.lend(1)).buffer
        assertSame<HeldLend>(HeldTake.Busy, held.lend(1))
        lent.next(4)
        held.back(lent.remaining())
        assertEquals(11L, held.remaining())
        assertEquals(bytes(4..14), assertIs<HeldTake.Bytes>(held.lend(11)).buffer.next(11), "in how many pieces they came is not seen")
        held.back(0)
        assertEquals(Owed.Yes, held.owed(), "the end")
        assertSame<HeldLend>(HeldOver.Finished, held.lend(1))
        assertEquals(Owed.No, held.owed())
    }

    @Test
    fun aReadThatNeedsMoreThanOnePieceHasThemJoinedAndOnlyMoreThanThereAreIsShort() {
        val held = held()
        assertSame<HeldLend>(HeldLend.Short, held.lend(16))
        val lent = assertIs<HeldTake.Bytes>(held.lend(15)).buffer
        assertEquals(bytes(0..11), lent.next(12))
        held.back(lent.remaining())
        assertEquals(bytes(12..14), assertIs<HeldTake.Bytes>(held.lend(3)).buffer.next(3))
    }

    @Test
    fun whatAReaderKeptIsReadBeforeWhatTheEndHeldAndThenComesTheStreamsEnd() {
        val kept = rested(4)
        val held = HeldStream(RestedRun().also { it.add(piece(6, 4)) }, HeldEnd.Finished, BufferFactory.Default)
        held.behind(kept)
        assertEquals(10, kept.remaining)
        assertEquals(bytes(0..9), kept.lend(10, BufferFactory.Default).next(10))
        assertSame(HeldOver.Finished, held.over())
        assertSame<HeldLend>(HeldOver.Finished, held.lend(1))
        // Nothing is there twice.
        held.behind(kept)
        kept.back(0)
        assertEquals(0, kept.remaining)
    }

    @Test
    fun aStreamLetGoWhileAReadHasItsBytesGivesNoReadAnyMore() {
        val held = held(HeldEnd.Open)
        assertIs<HeldTake.Bytes>(held.lend(1))
        held.free()
        held.back(3)
        assertSame<HeldLend>(HeldOver.Closed, held.lend(1))
        assertEquals(0L, held.remaining())
        assertEquals(Owed.No, held.owed())
    }

    private companion object {
        const val BIG = 65_536
        const val STEP = 1_024
        const val NEED = 9_000
    }
}
