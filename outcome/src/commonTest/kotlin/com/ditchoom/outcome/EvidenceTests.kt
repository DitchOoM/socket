package com.ditchoom.outcome

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class EvidenceTests {
    private val source = "0123456789".repeat(10)

    private fun EvidenceBudget.take(text: String) = capture(text.length.toLong(), text.length) { text[it].code.toByte() }

    @Test
    fun theCapTruncatesAndReportsIt() {
        val budget = EvidenceBudget(EvidenceLimits.Default.withPerFailureBytes(16))
        val e = budget.take(source)
        assertEquals(16, e.size)
        assertEquals(OriginalSize.Exactly(100L), e.originalSize)
        assertTrue(e.truncated)
        assertEquals(source.substring(0, 16), e.decodeToString())
        assertEquals("Evidence(size=16, originalSize=100, truncated)", e.toString())
    }

    @Test
    fun theBudgetStopsManyFailuresAddingUp() {
        val budget = EvidenceBudget(EvidenceLimits.Default.withPerFailureBytes(16).withTotalBytes(40))
        val first = budget.take(source)
        val second = budget.take(source)
        val third = budget.take(source)
        val fourth = budget.take(source)
        assertEquals(listOf(16, 16, 8, 0), listOf(first, second, third, fourth).map { it.size })
        assertTrue(fourth.truncated)
        assertEquals(OriginalSize.Exactly(100L), fourth.originalSize)
        assertEquals(0L, budget.remaining())
    }

    private object SampleCode : WireCode {
        override val wire: Long = 1
        override val name: String = "SAMPLE"
    }

    private class Bad(
        override val evidence: Evidence,
    ) : End.Violated {
        override val code: WireCode = SampleCode
        override val spec: SpecRef = SpecRef("test")
        override val at: FrameKind = FrameKind.None
        override val path: String = "Test/Bad"
    }

    private fun budget16() = EvidenceBudget(EvidenceLimits.Default.withPerFailureBytes(16).withTotalBytes(16))

    // (a) a failure's evidence is lent to the handling block: read after the block returns, it trips the guard
    @Test
    fun evidenceReadAfterTheBlockReturnsTripsTheGuard() {
        val budget = budget16()
        val bad = Bad(budget.take(source))
        var kept: Evidence? = null
        val got =
            Outcome.failed(bad).getOrElse { why ->
                kept = (why as End.Violated).evidence
                "handled"
            }
        assertEquals("handled", got)
        val e = kept!!
        val misuse = assertFailsWith<EvidenceReleased> { e.get(0) }
        assertEquals(16, misuse.size)
        assertTrue(misuse.message!!.contains("16") && misuse.message!!.contains("copy()"), misuse.message)
        assertFailsWith<EvidenceReleased> { e.decodeToString() }
        assertEquals("<16 bytes, released>", e.toString())
        assertEquals(16L, budget.remaining(), "the block's end gave the budget back")
    }

    @Test
    fun evidenceIsUsableInsideTheBlock() {
        val bad = Bad(budget16().take(source))
        val seen = Outcome.failed(bad).getOrElse { why -> (why as End.Violated).evidence.decodeToString() }
        assertEquals(source.substring(0, 16), seen)
    }

    @Test
    fun orReturnAndFoldReleaseToo() {
        val budget = budget16()
        val viaOrReturn = Bad(budget.take(source))

        fun unwrap(o: Outcome<Int, Failure>): Int {
            val v = o.orReturn { return -1 }
            return v
        }
        assertEquals(-1, unwrap(Outcome.failed(viaOrReturn)))
        assertEquals(16L, budget.remaining())
        assertFailsWith<EvidenceReleased> { viaOrReturn.evidence.get(0) }
        val viaFold = Bad(budget.take(source))
        assertEquals(2, Outcome.failed(viaFold).fold({ 1 }, { 2 }))
        assertEquals(16L, budget.remaining())
        assertFailsWith<EvidenceReleased> { viaFold.evidence.get(0) }
    }

    // (b) a copy taken inside the block is owned, unbudgeted and stays valid
    @Test
    fun aCopyTakenInTheBlockSurvives() {
        val budget = budget16()
        val bad = Bad(budget.take(source))
        val copy = Outcome.failed(bad).getOrElse { why -> (why as End.Violated).evidence.copy() }
        assertEquals(source.substring(0, 16), copy.decodeToString())
        assertEquals(16, copy.size)
        assertTrue(copy.truncated)
        assertEquals(16L, budget.remaining(), "the copy holds no budget")
        budget.close()
        assertEquals(source.substring(0, 16), copy.decodeToString(), "a copy outlives its budget")
    }

    // (c) a failure never given to a handling block is returned by the owner's close()
    @Test
    fun closingTheBudgetReturnsWhatIsStillHeld() {
        val budget = budget16()
        val e = budget.take(source)
        assertEquals(0L, budget.remaining())
        assertEquals(source.substring(0, 16), e.decodeToString())
        budget.close()
        assertEquals(16L, budget.remaining())
        assertFailsWith<EvidenceReleased> { e.get(0) }
        assertEquals("<16 bytes, released>", e.toString())
        assertEquals(0, budget.take(source).size, "a closed budget grants nothing")
    }

    // (d) the process-wide ceiling truncates across owners
    @Test
    fun theProcessCeilingTruncatesAFlood() {
        val owners = List(4) { EvidenceBudget(EvidenceLimits.Default.withPerFailureBytes(1_024).withTotalBytes(Long.MAX_VALUE / 8)) }
        var kept = 0L
        var last: Evidence? = null
        try {
            val big = "x".repeat(1_024)
            repeat(EvidenceBudget.PROCESS_CEILING_BYTES.toInt() / 1_024 + 64) { i ->
                val e = owners[i % 4].take(big)
                kept += e.size
                last = e // only the last is read; holding all 64 MiB would not fit a 48 MB Android heap
            }
            assertTrue(kept <= EvidenceBudget.PROCESS_CEILING_BYTES, "kept $kept")
            assertTrue(last!!.truncated)
        } finally {
            owners.forEach { it.close() }
        }
        assertEquals(1_024, owners[0].let { EvidenceBudget().take("x".repeat(1_024)) }.size, "closing gave the ceiling back")
    }

    @Test
    fun aSmallCopyIsWholeAndOwned() {
        val budget = EvidenceBudget()
        val live = "abc".encodeToByteArray()
        val e = budget.capture(3, 3) { live[it] }
        live[0] = 'z'.code.toByte()
        assertEquals("abc", e.decodeToString())
        assertFalse(e.truncated)
        assertEquals('b'.code.toByte(), e[1])
    }

    @Test
    fun fewerAvailableThanTheOriginalIsTruncatedToo() {
        val e = EvidenceBudget().capture(50, 10) { 1 }
        assertEquals(10, e.size)
        assertTrue(e.truncated)
    }

    @Test
    fun noBytesIsNone() {
        assertEquals(Evidence.None, EvidenceBudget().capture(0, 0) { 1 })
        assertFalse(Evidence.None.truncated)
    }

    @Test
    fun anOutOfRangeLimitIsRefused() {
        assertFailsWith<EvidenceLimitOutOfRange> { EvidenceLimits.Default.withPerFailureBytes(-1) }
        assertFailsWith<EvidenceLimitOutOfRange> { EvidenceLimits.Default.withTotalBytes(-1) }
    }

    @Test
    fun whatWasNotCountedIsSaidToBeAtLeastThatMuch() {
        val cut = EvidenceBudget().capture(OriginalSize.AtLeast(3), 3) { 'x'.code.toByte() }
        assertEquals(3, cut.size)
        assertTrue(cut.truncated, "though all that came was kept")
        assertEquals("Evidence(size=3, originalSize=at least 3, truncated)", cut.toString())
        assertNotEquals(cut, EvidenceBudget().capture(3, 3) { 'x'.code.toByte() })
    }
}
