package com.ditchoom.sansio.testkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The count gate: red when a count is over what the work allows, and the failure says which count, how many, and the bound. */
class CountGateTests {
    @Test
    fun aCallPerDatagramIsRedAgainstAnEngineThatBatchesEightAndNamesTheCount() {
        // 320 datagrams sent in forced bursts of 64; an engine that batches eight makes 40 calls, one that sends one by one makes 320.
        var calls = 0L
        forcedBursts(units = 320, burst = 64) { group -> calls += (group + 7) / 8 }
        assertEquals(40L, calls)
        listOf(CountLaws.perUnit("send calls", calls, units = 320, perUnit = 1, over = 8, unit = "datagram")).assertHold("batched")

        val oneByOne = 320L
        val failure =
            assertFailsWith<AssertionError> {
                listOf(
                    CountLaws.perUnit("send calls", oneByOne, units = 320, perUnit = 1, over = 8, unit = "datagram"),
                ).assertHold("one by one")
            }
        val said = failure.message.orEmpty()
        assertTrue("send calls: counted 320, at most 40 allowed" in said, said)
        assertTrue("320 datagrams at 1 per 8" in said, said)
    }

    @Test
    fun aPartialGroupStillCostsItsCall() {
        val law = CountLaws.perUnit("calls", counted = 3, units = 17, perUnit = 1, over = 8)
        assertSame(CountVerdict.Holds, law.verdict(), "17 pieces of work in groups of 8 is 3 calls")
        assertEquals(
            "calls: counted 4, at most 3 allowed (17 units at 1 per 8)",
            assertIs<CountVerdict.Broke>(CountLaws.perUnit("calls", 4, 17, 1, 8).verdict()).says,
        )
    }

    @Test
    fun aCountNoLawNamesIsAFailureToo() {
        val laws = listOf(CountLaws.atMost("a", 1, 1))
        assertEquals(listOf("b: no law, a new count"), laws.violations(counts = setOf("a", "b")))
    }

    @Test
    fun slackIsPartOfTheBoundAndShownInIt() {
        assertSame(CountVerdict.Holds, CountLaws.atMost("wakes", counted = 12, bound = 10, slack = 2).verdict())
        assertEquals(
            "wakes: counted 13, at most 12 allowed (bound 10 + slack 2)",
            assertIs<CountVerdict.Broke>(CountLaws.atMost("wakes", 13, 10, 2).verdict()).says,
        )
    }

    @Test
    fun forcedBurstsHandOverEveryUnitInGroupsWithTheRemainderLast() {
        val groups = ArrayList<Int>()
        forcedBursts(units = 10, burst = 4) { groups += it }
        assertEquals(listOf(4, 4, 2), groups)
    }
}
