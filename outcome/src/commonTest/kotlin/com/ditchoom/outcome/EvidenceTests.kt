package com.ditchoom.outcome

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EvidenceTests {
    private val source = "0123456789".repeat(10)

    private fun EvidenceBudget.take(text: String) = capture(text.length.toLong(), text.length) { text[it].code.toByte() }

    @Test
    fun theCapTruncatesAndReportsIt() {
        val budget = EvidenceBudget(EvidenceLimits.Default.withPerFailureBytes(16))
        val e = budget.take(source)
        assertEquals(16, e.size)
        assertEquals(100L, e.originalSize)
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
        assertEquals(100L, fourth.originalSize)
        assertEquals(0L, budget.remaining())
    }

    @Test
    fun releasingGivesTheBudgetBack() {
        val budget = EvidenceBudget(EvidenceLimits.Default.withPerFailureBytes(16).withTotalBytes(16))
        val e = budget.take(source)
        assertEquals(0L, budget.remaining())
        budget.release(e)
        assertEquals(16L, budget.remaining())
        budget.release(e)
        assertEquals(16L, budget.remaining(), "a release never lifts the budget past its total")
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
}
