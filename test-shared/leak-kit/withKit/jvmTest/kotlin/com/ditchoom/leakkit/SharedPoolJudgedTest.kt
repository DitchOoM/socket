package com.ditchoom.leakkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the kit says of runs of the shared pool that a test's tracked factories do not hold: kept by a named reserve, or lost. */
class SharedPoolJudgedTest {
    private fun judged(
        grew: Int,
        tracked: Int = 0,
        kept: Map<String, Int> = emptyMap(),
    ) = judgeSharedPool("aTest", grew, tracked, kept) { "[1 run(s) of 4 KiB]" }

    @Test
    fun aRunNobodyAccountsForIsUnseen() {
        val said = judged(grew = 3, tracked = 1, kept = mapOf("bank" to 1)).unseen
        assertTrue(said != null && said.startsWith("UNSEEN aTest: ") && "1 taken outside" in said && "4 KiB" in said, "$said")
    }

    @Test
    fun runsANamedReserveKeepsAreNamedAndNotUnseen() {
        val said = judged(grew = 40, kept = mapOf("copy slots" to 40, "bank" to 0))
        assertEquals("KEPT aTest: 40 run(s) in the copy slots", said.kept)
        assertNull(said.unseen)
    }

    @Test
    fun aPoolThatGotRunsBackLostNothing() = assertNull(judged(grew = -2).unseen)
}
