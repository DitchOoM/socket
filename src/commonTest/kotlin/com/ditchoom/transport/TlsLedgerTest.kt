package com.ditchoom.transport

import com.ditchoom.address.HostParse
import com.ditchoom.address.Host
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.ledger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The ledger of the TLS name rules: every row of [TlsNamesTable] by id. Our ids ([CaseId.Rfc]), nothing pinned: no external
 * suite runs these rules (tlsfuzzer and BoGo drive a TLS library's own state machine, which names no host rule of ours).
 */
internal class TlsLedgerTest : LedgerSuite() {
    private val table = TlsNamesTable()
    private val alpn = TlsAlpnTable()

    override val tables: List<ConformanceTable<*>> = listOf(table, alpn)

    override val ledger =
        ledger("tls-names") {
            for (row in table.rows) inProcess("tls-names", row.id)
            for (row in alpn.rows) inProcess("tls-alpn", row.id)
        }

    @Test
    fun everyRowThatIsNotDoneSaysWhy() {
        val notDone = table.rows.filter { it.notDone != null }
        assertTrue(notDone.size >= 2, "the deliberate gaps are listed, not forgotten: ${notDone.size}")
        assertEquals(emptyList(), notDone.filter { it.notDone!!.length < 40 }.map { it.id.source }, "a reason is a sentence")
    }

    @Test
    fun theRuleHoldsForLongAndOddHosts() {
        val long = "a".repeat(63) + "." + "b".repeat(63) + ".example"
        assertEquals(long, Host(long).certificateHost)
        val longU = "ü".repeat(40) + ".example"
        val a = Host(longU).certificateHost
        assertTrue(a.startsWith("xn--") && a.all { it.code < 0x80 }, a)
        assertIs<HostParse.Invalid>(Host.parse("..."))
    }
}
