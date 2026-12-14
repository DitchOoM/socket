package com.ditchoom.sansio.testkit.conformance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** An id a downstream project declares is matched exactly like a built-in one, and one statement may be covered by several rows. */
class CustomIdLedgerTest {
    private class Statement(
        val spec: String,
        val id: String,
    ) : SourceId(spec, "Statement(\"$spec\", \"$id\")"),
        CaseId.External

    private class Clause(
        val spec: String,
        val rule: String,
    ) : SourceId(spec, "Clause(\"$spec\", \"$rule\")")

    private val spec = "spec-a"
    private val statement = Statement(spec, "S-1")
    private val other = Statement(spec, "S-2")
    private val first = Clause(spec, "first")
    private val second = Clause(spec, "second")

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
    fun idsAreMatchedBySourceAndClass() {
        assertEquals(statement, Statement(spec, "S-1"))
        assertEquals(statement.hashCode(), Statement(spec, "S-1").hashCode())
        assertNotEquals<CaseId>(statement, Statement("spec-b", "S-1"))
        assertNotEquals<CaseId>(Clause(spec, "x"), object : SourceId(spec, "Clause(\"$spec\", \"x\")") {})
        assertEquals(spec, statement.suite)
        assertEquals("Clause(\"spec-a\", \"first\")", first.toString())
    }

    @Test
    fun aStatementCoveredByManyRowsNamesEachOfThem() {
        val table = rows("rules", listOf(first, second))
        val ledger =
            ledger(spec, listOf(statement, other)) {
                inRows("rules", statement, listOf(first, second))
                notApplicable(other, NaReason.RoleNotPlayed)
            }
        ledger.check(listOf(table))
        assertTrue(ledger.summary().contains("1 in process"))
    }

    @Test
    fun aRowRemovedFromTheTableFailsTheLedger() {
        val table = rows("rules", listOf(first))
        val ledger =
            ledger(spec, listOf(statement)) {
                inRows("rules", statement, listOf(first, second))
            }
        val failure = assertFailsWith<AssertionError> { ledger.check(listOf(table)) }
        assertTrue(failure.message!!.contains("has no row ${second.source}"), failure.message)
    }

    @Test
    fun anExternalIdOutsideThePinnedListFailsTheLedger() {
        val ledger = ledger(spec, listOf(statement)) { notApplicable(other, NaReason.RoleNotPlayed) }
        assertFailsWith<AssertionError> { ledger.check(emptyList()) }
    }

    @Test
    fun oneRowIsInProcessAndSeveralMustBeNamedAsRows() {
        assertFailsWith<IllegalArgumentException> { Disposition.InRows("rules", listOf(first)) }
    }
}
