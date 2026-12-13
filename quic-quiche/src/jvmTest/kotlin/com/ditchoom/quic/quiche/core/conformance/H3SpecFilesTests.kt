package com.ditchoom.quic.quiche.core.conformance

import com.ditchoom.sansio.testkit.conformance.Disposition
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * What only a JVM can check, because it reads the repository's files: the Kotlin case list, rows and ledger against the
 * files the external lane runs from (`cases.txt`, `expected-failures.txt`), and the tests the ledger names against the
 * `:http3` sources. Everything else about the ledger is common (`H3SpecLedgerTest`); these read files, which Kotlin/Native
 * and Android tests cannot find from a working directory of their own.
 */
class H3SpecFilesTests {
    private fun lines(property: String): List<String> =
        File(assertNotNull(System.getProperty(property), "the jvmTest task sets $property"))
            .readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }

    /** The Kotlin list is the snapshot of the pinned binary's output, case for case. */
    @Test
    fun theKotlinCaseListIsTheCommittedSnapshot() {
        assertEquals(lines("h3spec.cases"), H3SPEC_CASES.map { it.description })
        assertEquals(86, H3SPEC_CASES.size)
    }

    /** The deviating rows are the cases `expected-failures.txt` lists, no more and no fewer: what the external lane knows it fails. */
    @Test
    fun theDeviatingRowsAreExactlyTheCasesTheExternalLaneKnowsItFails() {
        val listed = lines("h3spec.expectedFailures").map { it.substringBefore('\t').removePrefix("QUIC servers ") }
        val deviating = H3SPEC_TRANSPORT_ROWS.filterNot { it.conforms }.map { it.id.description }
        assertEquals(listed.sorted(), deviating.sorted(), "one deviating row for each case h3spec fails")
    }

    /** Every test the ledger names (`Class#method`) is a function of that class in the `:http3` sources: a renamed test breaks the ledger. */
    @Test
    fun everyTestTheLedgerNamesExists() {
        val root = File(assertNotNull(System.getProperty("h3spec.http3Tests"), "h3spec.http3Tests"))
        val sources = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.associate { it.nameWithoutExtension to it.readText() }
        val missing = mutableListOf<String>()
        for ((id, disposition) in H3SPEC_LEDGER.entries) {
            if (disposition !is Disposition.InTests) continue
            for (named in disposition.tests) {
                val (owner, method) =
                    Regex("^([A-Za-z0-9]+)#([A-Za-z0-9_]+)").find(named)?.destructured ?: error("not Class#method: $named")
                val source = sources[owner]
                if (source == null || !Regex("fun\\s+`?$method\\b").containsMatchIn(source)) missing += "$named (for ${id.source})"
            }
        }
        assertTrue(missing.isEmpty(), "ledger names tests that do not exist:\n" + missing.joinToString("\n"))
    }
}
