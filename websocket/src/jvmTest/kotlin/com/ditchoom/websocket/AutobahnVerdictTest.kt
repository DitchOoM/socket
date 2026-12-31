package com.ditchoom.websocket

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The judgement [AutobahnClientTest] ends on, fed index.json text: it goes red for each wrong run, which proves it can. */
class AutobahnVerdictTest {
    private fun index(vararg cases: Triple<String, String, String>): String =
        cases.joinToString(",", prefix = """{"Agent":{""", postfix = "}}") { (id, behavior, close) ->
            """"$id":{"behavior":"$behavior","behaviorClose":"$close","duration":3,"remoteCloseCode":1000,"reportfile":"x.json"}"""
        }

    private fun verdicts(vararg cases: Triple<String, String, String>): List<AutobahnVerdict> =
        assertIs<AutobahnIndex.Read>(readAutobahnIndex(index(*cases), "Agent")).verdicts

    private fun problems(
        all: List<AutobahnVerdict>,
        excluded: List<Excluded> = emptyList(),
        suite: Int = all.size,
        expected: Int = suite,
    ) = judge(all, suite, expected, excluded).problems

    @Test
    fun aFailedCaseIsRedAndNamed() {
        val all = verdicts(Triple("1.1.1", "OK", "OK"), Triple("1.1.2", "FAILED", "OK"))
        assertEquals(listOf("case 1.1.2: behavior=FAILED behaviorClose=OK"), problems(all))
    }

    @Test
    fun everyVerdictThatIsNotOkNonStrictOrInformationalIsRed() {
        for (bad in listOf("FAILED", "WRONG CODE", "UNCLEAN", "FAILED BY CLIENT", "UNIMPLEMENTED", "SOMETHING NEW")) {
            assertEquals(1, problems(verdicts(Triple("7.1.1", bad, "OK"))).size, "behavior $bad")
            assertEquals(1, problems(verdicts(Triple("7.1.1", "OK", bad))).size, "behaviorClose $bad")
        }
    }

    @Test
    fun okNonStrictAndInformationalAreGreen() {
        val all = verdicts(Triple("1.1.1", "OK", "OK"), Triple("6.4.1", "NON-STRICT", "OK"), Triple("7.1.1", "OK", "INFORMATIONAL"))
        assertEquals(emptyList(), problems(all))
    }

    @Test
    fun anExcludedCaseThatFailsIsListedNotRed() {
        val all = verdicts(Triple("12.1.1", "UNIMPLEMENTED", "UNIMPLEMENTED"), Triple("1.1.1", "OK", "OK"))
        val judged = judge(all, 2, 2, listOf(Excluded("12.1.1", "no compression")))
        assertEquals(emptyList(), judged.problems)
        assertEquals(1, judged.excludedAsExpected.size)
        assertTrue("12.1.1" in judged.excludedAsExpected.single() && "no compression" in judged.excludedAsExpected.single())
    }

    @Test
    fun anExcludedCaseThatPassesIsRed() {
        val all = verdicts(Triple("12.1.1", "OK", "OK"))
        val found = problems(all, listOf(Excluded("12.1.1", "no compression")))
        assertEquals(1, found.size)
        assertTrue("12.1.1" in found.single() && "passes" in found.single(), found.single())
    }

    @Test
    fun anExclusionOfACaseTheReportLacksIsRedAndAReasonCannotBeEmpty() {
        val all = verdicts(Triple("1.1.1", "OK", "OK"))
        assertEquals(1, problems(all, listOf(Excluded("9.9.9", "typo"))).size)
        assertFailsWith<IllegalArgumentException> { Excluded("1.1.1", " ") }
    }

    @Test
    fun aReportWithFewerCasesThanTheSuiteListsIsRed() {
        val all = verdicts(Triple("1.1.1", "OK", "OK"))
        assertEquals(1, problems(all, suite = 2, expected = 2).size)
    }

    @Test
    fun aSuiteThatIsNotTheCaseCountOfThePinnedImageIsRed() {
        val all = verdicts(Triple("1.1.1", "OK", "OK"))
        assertEquals(1, problems(all, suite = 1, expected = 517).size)
    }

    @Test
    fun casesComeBackInNumericOrder() {
        val all =
            verdicts(Triple("10.1.1", "OK", "OK"), Triple("2.10", "OK", "OK"), Triple("2.9", "OK", "OK"), Triple("1.2.1", "OK", "OK"))
        assertEquals(listOf("1.2.1", "2.9", "2.10", "10.1.1"), all.map { it.id })
    }

    @Test
    fun anAgentWithNoCasesIsNotAGreenRun() {
        assertIs<AutobahnIndex.NoCases>(readAutobahnIndex(index(Triple("1.1.1", "OK", "OK")), "Other"))
        assertIs<AutobahnIndex.NoCases>(readAutobahnIndex("{}", "Agent"))
        assertIs<AutobahnIndex.NoCases>(readAutobahnIndex("""{"Agent":{}}""", "Agent"))
    }

    @Test
    fun theCrossCheckIsRedForACaseOnOneSideAndForADifferentVerdict() {
        val all = verdicts(Triple("1.1.1", "OK", "OK"), Triple("6.4.1", "NON-STRICT", "OK"), Triple("7.1.1", "OK", "INFORMATIONAL"))
        val same = mapOf("1.1.1" to "OK", "6.4.1" to "OK", "7.1.1" to "INFORMATIONAL")
        assertEquals(emptyList(), compareWithPort(all, same))
        assertEquals(1, compareWithPort(all, same - "1.1.1").size, "a case the port lacks")
        assertEquals(1, compareWithPort(all, same + ("9.9.9" to "OK")).size, "a case only the port has")
        assertEquals(1, compareWithPort(all, same + ("1.1.1" to "FAILED")).size, "the port fails what the suite passes")
        val failed = verdicts(Triple("1.1.1", "FAILED", "OK"))
        assertEquals(1, compareWithPort(failed, mapOf("1.1.1" to "OK")).size, "the port passes what the suite fails")
        assertEquals(emptyList(), compareWithPort(failed, mapOf("1.1.1" to "FAILED")))
    }
}
