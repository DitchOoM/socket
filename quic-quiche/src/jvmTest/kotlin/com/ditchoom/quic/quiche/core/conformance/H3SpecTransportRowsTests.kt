package com.ditchoom.quic.quiche.core.conformance

import com.ditchoom.quic.QuicError
import com.ditchoom.testkit.flight.recordedTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The 14 h3spec cases that probe QUIC transport behaviour, in process: a real quiche client and server on virtual time, the
 * client's packets rewritten by the simulation library's injector into the malformed ones h3spec sends (RFC 9000 §7.4, §12.4,
 * §17.2, §17.3.1, §18.2), and the error our stack reports for each read back. h3spec itself stays as the cross-check: these
 * rows say what each case does in the engine we ship, and the ledger below keeps the two lists one list.
 */
class H3SpecTransportRowsTests {
    /** The rows are the cases `http3/h3spec/expected-failures.txt` lists, no more and no fewer: the ledger of the external lane's 14. */
    @Test
    fun theRowsAreExactlyTheCasesTheExternalLaneKnowsItFails() {
        val path = assertNotNull(System.getProperty("h3spec.expectedFailures"), "the jvmTest task names the h3spec expected-failures file")
        val listed =
            File(path)
                .readLines()
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .map { it.substringBefore('\t') }
        assertEquals(
            listed.sorted(),
            H3SPEC_TRANSPORT_ROWS.map { it.description }.sorted(),
            "one row for each case h3spec fails on QUIC transport",
        )
        assertEquals(14, H3SPEC_TRANSPORT_ROWS.size)
    }

    /**
     * The ledger covers h3spec's pinned case list exactly (cases.txt, taken from the pinned binary's own output), each case
     * once, and the cases it hands to these rows are the rows' cases. A case missing, extra or twice fails.
     */
    @Test
    fun theLedgerCoversEveryH3SpecCaseExactlyOnce() {
        fun lines(property: String) =
            File(assertNotNull(System.getProperty(property), property)).readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        val cases = lines("h3spec.cases")
        val ledger = lines("h3spec.ledger").map { it.split('\t') }
        assertEquals(86, cases.size)
        assertEquals(cases.sorted(), ledger.map { it[0] }.sorted(), "the ledger lists every case once")
        val dispositions = ledger.map { it[1].substringBefore('(') }.toSet()
        assertTrue(dispositions.all { it in setOf("InProcess", "Gap", "ExternalOnly") }, "unknown disposition in $dispositions")
        val handedToRows = ledger.filter { it[2].startsWith("H3SpecTransportRowsTests") }.map { "QUIC servers " + it[0] }
        assertEquals(H3SPEC_TRANSPORT_ROWS.map { it.description }.sorted(), handedToRows.sorted())
    }

    /** Every row holds the stack to what it does today, and says so when the stack starts doing what the RFC requires. */
    @Test
    fun everyRowHoldsTheStackToTheErrorItReports() =
        recordedTest {
            val failures =
                H3SPEC_TRANSPORT_ROWS.mapNotNull { row ->
                    val observed = H3SpecTransportRowRunner.observe(row.tamper)
                    row.verdict(observed)?.let { "${row.description}\n    $it" }
                }
            assertTrue(failures.isEmpty(), "rows red:\n" + failures.joinToString("\n"))
        }

    /** The typed error behind a close is the sealed one the RFC's code names, not a bare number. */
    @Test
    fun theErrorAClosedConnectionReportsIsTheTypedOneItsCodeNames() {
        assertIs<QuicError.TransportParameterError>(H3SpecTransportRowRunner.typed(0x8))
        assertIs<QuicError.FrameEncodingError>(H3SpecTransportRowRunner.typed(0x7))
        assertIs<QuicError.ProtocolViolation>(H3SpecTransportRowRunner.typed(0xA))
    }

    /**
     * The red half of red-then-green: with the forged packet made useless (the ClientHello left fine, or the packet corrupted
     * so no key opens it) every row is red, none lands on what it pins. So no row passes for a reason other than its packet.
     */
    @Test
    fun withoutAWorkingForgedPacketEveryRowIsRed() =
        recordedTest {
            val unexpected =
                H3SPEC_TRANSPORT_ROWS.filter { row -> H3SpecTransportRowRunner.observe(row.tamper.broken()) == row.pinned }
            assertTrue(
                unexpected.isEmpty(),
                "rows that do not need their forged packet:\n" + unexpected.joinToString("\n") { it.description },
            )
        }
}
