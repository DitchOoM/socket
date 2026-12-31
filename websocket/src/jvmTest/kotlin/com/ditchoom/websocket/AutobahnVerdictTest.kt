package com.ditchoom.websocket

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The check [AutobahnClientTest] ends on, fed index.json text: it goes red for a bad verdict, which proves it can. */
class AutobahnVerdictTest {
    private fun index(vararg cases: Triple<String, String, String>): String =
        cases.joinToString(",", prefix = """{"Agent":{""", postfix = "}}") { (id, behavior, close) ->
            """"$id":{"behavior":"$behavior","behaviorClose":"$close","duration":3,"remoteCloseCode":1000,"reportfile":"x.json"}"""
        }

    private fun verdicts(json: String): List<AutobahnVerdict> = assertIs<AutobahnIndex.Read>(readAutobahnIndex(json, "Agent")).verdicts

    @Test
    fun aFailedCaseIsRed() {
        val all = verdicts(index(Triple("1.1.1", "OK", "OK"), Triple("1.1.2", "FAILED", "OK")))
        assertEquals(listOf("1.1.2"), all.filter { it.fails }.map { it.id })
    }

    @Test
    fun aFailedCloseIsRed() {
        val all = verdicts(index(Triple("7.1.1", "OK", "FAILED")))
        assertTrue(all.single().fails)
    }

    @Test
    fun aWrongCloseCodeIsRed() {
        val all = verdicts(index(Triple("7.5.1", "OK", "WRONG CODE")))
        assertTrue(all.single().fails)
    }

    @Test
    fun anUncleanCloseAndAClientFailureAreRed() {
        val all = verdicts(index(Triple("7.1.2", "UNCLEAN", "OK"), Triple("7.1.3", "OK", "FAILED BY CLIENT")))
        assertEquals(listOf("7.1.2", "7.1.3"), all.filter { it.fails }.map { it.id })
    }

    @Test
    fun okNonStrictAndInformationalAreGreen() {
        val all = verdicts(index(Triple("1.1.1", "OK", "OK"), Triple("6.4.1", "NON-STRICT", "OK"), Triple("7.1.1", "OK", "INFORMATIONAL")))
        assertTrue(all.none { it.fails })
        assertTrue(all.none { it.unimplemented })
    }

    @Test
    fun anUnimplementedCaseIsListedAndNotFailed() {
        val all = verdicts(index(Triple("12.1.1", "UNIMPLEMENTED", "UNIMPLEMENTED"), Triple("1.1.1", "OK", "OK")))
        assertTrue(all.none { it.fails })
        assertEquals(listOf("12.1.1"), all.filter { it.unimplemented }.map { it.id })
        assertTrue("case 12.1.1" in AutobahnVerdict.table(all), "the table lists it")
    }

    @Test
    fun anUnimplementedCaseWithAFailedCloseStillFails() {
        val all = verdicts(index(Triple("12.1.2", "UNIMPLEMENTED", "FAILED")))
        assertTrue(all.single().fails)
        assertTrue(all.none { it.unimplemented })
    }

    @Test
    fun casesComeBackInNumericOrder() {
        val all =
            verdicts(
                index(Triple("10.1.1", "OK", "OK"), Triple("2.10", "OK", "OK"), Triple("2.9", "OK", "OK"), Triple("1.2.1", "OK", "OK")),
            )
        assertEquals(listOf("1.2.1", "2.9", "2.10", "10.1.1"), all.map { it.id })
    }

    @Test
    fun anAgentWithNoCasesIsNotAGreenRun() {
        assertIs<AutobahnIndex.NoCases>(readAutobahnIndex(index(Triple("1.1.1", "OK", "OK")), "Other"))
        assertIs<AutobahnIndex.NoCases>(readAutobahnIndex("{}", "Agent"))
    }
}
