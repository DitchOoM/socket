package com.ditchoom.sansio.testkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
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
        assertNull(law.violation(), "17 pieces of work in groups of 8 is 3 calls")
        assertEquals("calls: counted 4, at most 3 allowed (17 units at 1 per 8)", CountLaws.perUnit("calls", 4, 17, 1, 8).violation())
    }

    @Test
    fun aCountNoLawNamesIsAFailureToo() {
        val laws = listOf(CountLaws.atMost("a", 1, 1))
        assertEquals(listOf("b: no law, a new count"), laws.violations(counts = setOf("a", "b")))
    }

    @Test
    fun slackIsPartOfTheBoundAndShownInIt() {
        assertNull(CountLaws.atMost("wakes", counted = 12, bound = 10, slack = 2).violation())
        assertEquals("wakes: counted 13, at most 12 allowed (bound 10 + slack 2)", CountLaws.atMost("wakes", 13, 10, 2).violation())
    }

    @Test
    fun forcedBurstsHandOverEveryUnitInGroupsWithTheRemainderLast() {
        val groups = ArrayList<Int>()
        forcedBursts(units = 10, burst = 4) { groups += it }
        assertEquals(listOf(4, 4, 2), groups)
    }
}
