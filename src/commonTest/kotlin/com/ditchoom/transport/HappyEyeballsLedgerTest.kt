package com.ditchoom.transport

import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.ledger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The RFC 8305 ledger: every row of [HappyEyeballsTable] by id, and the rules that existing tests (not table rows) stand for.
 * These ids are our own ([CaseId.Rfc]), so nothing is pinned to an external list.
 */
internal class HappyEyeballsLedgerTest : LedgerSuite() {
    private val table = HappyEyeballsTable()

    override val tables: List<ConformanceTable<*>> = listOf(table)

    override val ledger =
        ledger("rfc8305") {
            for (row in table.rows) inProcess("happy-eyeballs-8305", row.id)
            inTests(
                CaseId.Rfc(8305, "3", "an address literal needs no DNS"),
                "HostResolverTests#theResolverAnswersAnAddressLiteralWithItselfWithoutAskingDns",
            )
            inTests(
                CaseId.Rfc(8305, "4", "the platform resolvers' own answer is interleaved"),
                "HostResolverTests#familiesAreInterleavedStartingWithTheResolversFirst",
            )
        }

    @Test
    fun everyRowThatIsNotDoneSaysWhy() {
        val notDone = table.rows.filter { it.notDone != null }
        assertTrue(notDone.size >= 5, "the deliberate gaps are listed, not forgotten: ${notDone.size}")
        assertEquals(emptyList(), notDone.filter { it.notDone!!.length < 40 }.map { it.id.source }, "a reason is a sentence")
    }
}
