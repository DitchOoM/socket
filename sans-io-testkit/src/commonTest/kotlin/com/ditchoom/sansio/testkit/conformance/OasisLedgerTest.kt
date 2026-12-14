package com.ditchoom.sansio.testkit.conformance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** An OASIS statement id is an external id matched exactly, and a statement may be covered by several rows. */
class OasisLedgerTest {
    private val spec = "mqtt-3.1.1"
    private val statement = CaseId.Oasis(spec, "MQTT-2.2.2-2")
    private val other = CaseId.Oasis(spec, "MQTT-3.3.1-4")
    private val pubRel = CaseId.OasisClause(spec, "3.6.1", "PUBREL flags")
    private val subscribe = CaseId.OasisClause(spec, "3.8.1", "SUBSCRIBE flags")

    // Anonymous, so the test runner does not take the table for a test class of its own.
    private fun rows(
        name: String,
        ids: List<CaseId>,
    ): ConformanceTable<Unit> =
        object : ConformanceTable<Unit>(name) {
            override val cases: List<Case<Unit>> = ids.map { Case(it, script { }, Unit) }

            override fun observe(
                case: Case<Unit>,
                steps: List<Step>,
            ) = Unit
        }

    @Test
    fun idsAreMatchedByTheSpecAndTheStatement() {
        assertEquals(statement, CaseId.Oasis(spec, "MQTT-2.2.2-2"))
        assertNotEquals<CaseId>(statement, CaseId.Oasis("mqtt-5.0", "MQTT-2.2.2-2"))
        assertEquals(spec, statement.suite)
        assertEquals("CaseId.Oasis(\"mqtt-3.1.1\", \"MQTT-2.2.2-2\")", statement.source)
        assertEquals("CaseId.OasisClause(\"mqtt-3.1.1\", \"3.6.1\", \"PUBREL flags\")", pubRel.source)
    }

    @Test
    fun aStatementCoveredByManyRowsNamesEachOfThem() {
        val table = rows("flags", listOf(pubRel, subscribe))
        val ledger =
            ledger(spec, listOf(statement, other)) {
                inRows("flags", statement, listOf(pubRel, subscribe))
                notApplicable(other, NaReason.RoleNotPlayed)
            }
        ledger.check(listOf(table))
        assertTrue(ledger.summary().contains("1 in process"))
    }

    @Test
    fun aRowRemovedFromTheTableFailsTheLedger() {
        val table = rows("flags", listOf(pubRel))
        val ledger =
            ledger(spec, listOf(statement)) {
                inRows("flags", statement, listOf(pubRel, subscribe))
            }
        val failure = assertFailsWith<AssertionError> { ledger.check(listOf(table)) }
        assertTrue(failure.message!!.contains("has no row ${subscribe.source}"), failure.message)
    }

    @Test
    fun oneRowIsInProcessAndSeveralMustBeNamedAsRows() {
        assertFailsWith<IllegalArgumentException> { Disposition.InRows("flags", listOf(pubRel)) }
    }
}
