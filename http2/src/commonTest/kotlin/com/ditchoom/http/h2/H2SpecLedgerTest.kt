package com.ditchoom.http.h2

import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Deviation
import com.ditchoom.sansio.testkit.conformance.ExternalReason
import com.ditchoom.sansio.testkit.conformance.H2SpecGroup
import com.ditchoom.sansio.testkit.conformance.Ledger
import com.ditchoom.sansio.testkit.conformance.LedgerBuilder
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.NaReason
import com.ditchoom.sansio.testkit.conformance.ledger
import kotlin.test.Test
import kotlin.test.assertTrue

private fun hs(
    group: H2SpecGroup,
    section: String,
    number: Int,
) = CaseId.H2Spec(group, section, number)

private fun LedgerBuilder.row(
    id: CaseId.H2Spec,
    row: CaseId = id,
    deviation: Deviation? = null,
) = inProcess("h2", id, row, deviation)

/**
 * h2spec's client run (`h2spec client`, 57 cases): the cases a client is held to, every one a row of the H2 table. A case the table
 * had as a rule row of its own before maps to that row.
 */
internal class H2SpecClientLedgerTest : LedgerSuite() {
    override val tables: List<ConformanceTable<*>> = listOf(ConformanceTest())

    override val ledger: Ledger =
        ledger("h2spec-client", h2specClientPinned) {
            // rows with h2spec's own id
            for (id in h2specClientCases.keys) if (id in ownIds) row(id, deviation = deviationOf(id))
            // rows the table had as RFC rules
            for ((id, rule) in sharedRules) row(id, rfcId(rule))
        }

    private val ownIds: Set<CaseId.H2Spec> get() = h2specRows.map { it.id }.filterIsInstance<CaseId.H2Spec>().toSet()

    private fun deviationOf(id: CaseId.H2Spec): Deviation? =
        // RFC 9113 §5.1: after a RST_STREAM the stream error is STREAM_CLOSED; the client fails the connection (stricter, h2spec accepts it).
        if (id.section == "5.1" && id.number in 5..7) Deviation.ConnectionErrorForStreamError else null
}

private val c = H2SpecGroup.Client

/** The client cases the table already held as an RFC rule row, by the row's "section rule" label. */
private val sharedRules: Map<CaseId.H2Spec, String> =
    mapOf(
        hs(c, "4.2", 2) to "4.2 frame above MAX_FRAME_SIZE",
        hs(c, "6.1", 1) to "6.1 DATA on stream 0",
        hs(c, "6.1", 3) to "6.1 DATA padding too long",
        hs(c, "6.2", 2) to "6.2 HEADERS on stream 0",
        hs(c, "6.2", 3) to "6.2 HEADERS padding too long",
        hs(c, "6.3", 1) to "6.3 PRIORITY on stream 0",
        hs(c, "6.3", 2) to "6.3 PRIORITY of the wrong size",
        hs(c, "6.4", 1) to "6.4 RST_STREAM on stream 0",
        hs(c, "6.4", 2) to "6.4 RST_STREAM on an idle stream",
        hs(c, "6.4", 3) to "6.4 RST_STREAM of the wrong size",
        hs(c, "6.5", 1) to "6.5 SETTINGS ACK with a payload",
        hs(c, "6.5", 2) to "6.5 SETTINGS on a stream",
        hs(c, "6.5", 3) to "6.5 SETTINGS not a multiple of 6",
        hs(c, "6.5.2", 1) to "6.5.2 INITIAL_WINDOW_SIZE above 2^31-1",
        hs(c, "6.5.2", 2) to "6.5.2 MAX_FRAME_SIZE below 2^14",
        hs(c, "6.5.2", 3) to "6.5.2 MAX_FRAME_SIZE above 2^24-1",
        hs(c, "6.5.2", 4) to "6.5.2 an unknown setting is ignored",
        hs(c, "6.7", 3) to "6.7 PING on a stream",
        hs(c, "6.7", 4) to "6.7 PING of the wrong size",
        hs(c, "6.8", 1) to "6.8 GOAWAY on a stream",
        hs(c, "6.9", 1) to "6.9 WINDOW_UPDATE of 0 on the connection",
        hs(c, "6.9", 2) to "6.9 WINDOW_UPDATE of 0 on a stream",
        hs(c, "6.9", 3) to "6.9 WINDOW_UPDATE of the wrong size",
    )

/**
 * h2spec's server run (generic, http2, hpack: 147 cases): what each case is for a client. A server case about the bytes a server
 * receives from a client becomes the row for the same rule in the other direction (what a client does with the same bytes from
 * its server); a case that is a request-side or server-side duty is not applicable; the three that need a request body in flight
 * are owed rows.
 */
internal class H2SpecServerLedgerTest : LedgerSuite() {
    override val tables: List<ConformanceTable<*>> = listOf(ConformanceTest())

    private val h = H2SpecGroup.Http2
    private val g = H2SpecGroup.Generic
    private val p = H2SpecGroup.Hpack

    override val ledger: Ledger =
        ledger("h2spec", h2specServerPinned) {
            // generic: valid frames and exchanges: rows of the generic group, one per case (2.x to 5.x)
            for (id in h2specGenericCases.keys) {
                if (id.section == "1") notApplicable(id, NaReason.RoleNotPlayed) else inProcess("h2", id)
            }
            // http2
            na(h, "3.5", 1, 2)
            to(h, "4.1", 1..3) { hs(c, "4.1", it) }
            to(h, "4.2", 1..3) { n -> if (n == 2) rfcId("4.2 frame above MAX_FRAME_SIZE") else hs(c, "4.2", n) }
            to(h, "4.3", 1..1) { hs(c, "4.3", 1) }
            rule(h, "4.3", 2, "6.10 PRIORITY inside a header block")
            rule(h, "4.3", 3, "6.10 HEADERS of another stream inside a header block")
            rule(h, "5.1.1", 1, "5.1.1 HEADERS on an even (server) stream")
            na(h, "5.1.1", 2)
            owed(h, "5.1.2", 1)
            to(h, "5.1", 1..4) { hs(c, "5.1", it) }
            to(h, "5.1", 5..7) { hs(c, "5.1", it + 3) }
            to(h, "5.1", 8..10) { hs(c, "5.1", it - 3) }
            to(h, "5.1", 11..13) { hs(c, "5.1", it - 3) }
            rule(h, "5.3.1", 1, "6.2 HEADERS with a priority depending on its own stream")
            rule(h, "5.3.1", 2, "6.3 PRIORITY depending on its own stream is ignored")
            to(h, "5.4.1", 1..2) { hs(c, "5.4.1", it) }
            to(h, "5.5", 1..1) { hs(c, "5.5", 1) }
            rule(h, "5.5", 2, "4.3 an unknown frame inside a header block")
            to(h, "6.10", 1..6) { hs(c, "6.10", it) }
            rule(h, "6.1", 1, "6.1 DATA on stream 0")
            to(h, "6.1", 2..2) { hs(c, "6.1", 2) }
            rule(h, "6.1", 3, "6.1 DATA padding too long")
            to(h, "6.2", 1..1) { hs(c, "6.2", 1) }
            rule(h, "6.2", 2, "6.10 HEADERS of another stream inside a header block")
            rule(h, "6.2", 3, "6.2 HEADERS on stream 0")
            rule(h, "6.2", 4, "6.2 HEADERS padding too long")
            rule(h, "6.3", 1, "6.3 PRIORITY on stream 0")
            rule(h, "6.3", 2, "6.3 PRIORITY of the wrong size")
            rule(h, "6.4", 1, "6.4 RST_STREAM on stream 0")
            rule(h, "6.4", 2, "6.4 RST_STREAM on an idle stream")
            rule(h, "6.4", 3, "6.4 RST_STREAM of the wrong size")
            rule(h, "6.5.2", 1, "6.5.2 ENABLE_PUSH = 2")
            rule(h, "6.5.2", 2, "6.5.2 INITIAL_WINDOW_SIZE above 2^31-1")
            rule(h, "6.5.2", 3, "6.5.2 MAX_FRAME_SIZE below 2^14")
            rule(h, "6.5.2", 4, "6.5.2 MAX_FRAME_SIZE above 2^24-1")
            rule(h, "6.5.2", 5, "6.5.2 an unknown setting is ignored")
            owed(h, "6.5.3", 1)
            to(h, "6.5.3", 2..2) { hs(c, "6.5.3", 1) }
            rule(h, "6.5", 1, "6.5 SETTINGS ACK with a payload")
            rule(h, "6.5", 2, "6.5 SETTINGS on a stream")
            rule(h, "6.5", 3, "6.5 SETTINGS not a multiple of 6")
            to(h, "6.7", 1..2) { hs(c, "6.7", it) }
            rule(h, "6.7", 3, "6.7 PING on a stream")
            rule(h, "6.7", 4, "6.7 PING of the wrong size")
            rule(h, "6.8", 1, "6.8 GOAWAY on a stream")
            owed(h, "6.9.1", 1)
            to(h, "6.9.1", 2..3) { hs(c, "6.9.1", it - 1) }
            owed(h, "6.9.2", 1)
            owed(h, "6.9.2", 2)
            rule(h, "6.9.2", 3, "6.5.2 INITIAL_WINDOW_SIZE above 2^31-1")
            rule(h, "6.9", 1, "6.9 WINDOW_UPDATE of 0 on the connection")
            rule(h, "6.9", 2, "6.9 WINDOW_UPDATE of 0 on a stream")
            rule(h, "6.9", 3, "6.9 WINDOW_UPDATE of the wrong size")
            rule(h, "7", 1, "7 GOAWAY with an unknown error code")
            rule(h, "7", 2, "7 RST_STREAM with an unknown error code")
            rule(h, "8.1.2.1", 1, "8.2.1 an unknown pseudo-field")
            rule(h, "8.1.2.1", 2, "8.3 a request pseudo-field in a response")
            rule(h, "8.1.2.1", 3, "8.1 pseudo-fields in trailers")
            rule(h, "8.1.2.1", 4, "8.3 a pseudo-field after a regular one")
            rule(h, "8.1.2.2", 1, "8.2.2 a connection-specific field")
            na(h, "8.1.2.2", 2)
            na(h, "8.1.2.3", 1, 2, 3, 4, 5, 6, 7)
            rule(h, "8.1.2.6", 1, "8.1.1 content shorter than content-length")
            rule(h, "8.1.2.6", 2, "8.1.1 content shorter than content-length over two DATA frames")
            rule(h, "8.1.2", 1, "8.2.1 an upper-case name")
            rule(h, "8.1", 1, "8.1 trailers that do not end the stream")
            rule(h, "8.2", 1, "8.4 PUSH_PROMISE with push disabled")
            // hpack
            rule(p, "2.3.3", 1, "7541 2.3.3 index past both tables")
            rule(p, "2.3.3", 2, "7541 2.3.3 a literal with an index past both tables")
            rule(p, "4.2", 1, "7541 4.2 table size update after a field")
            rule(p, "5.2", 1, "7541 5.2 Huffman padding past 7 bits")
            rule(p, "5.2", 2, "7541 5.2 Huffman padding not all ones")
            rule(p, "5.2", 3, "7541 5.2 EOS inside a Huffman string")
            rule(p, "6.1", 1, "7541 2.3.3 index 0")
            rule(p, "6.3", 1, "7541 4.2 table size above the setting")
        }

    @Test
    fun everyRowOfTheTableIsNamedByALedger() {
        val named = HashSet<CaseId>()
        for (l in listOf(H2LedgerTest().ledger, H2SpecClientLedgerTest().ledger, ledger)) {
            for (d in l.entries.values) if (d is com.ditchoom.sansio.testkit.conformance.Disposition.InProcess) named += d.row
        }
        val unnamed = ConformanceTest().cases.map { it.id }.filter { it !in named }
        assertTrue(unnamed.isEmpty(), "rows no ledger names: " + unnamed.joinToString { it.source })
    }
}

private fun LedgerBuilder.na(
    group: H2SpecGroup,
    section: String,
    vararg numbers: Int,
) {
    for (n in numbers) notApplicable(hs(group, section, n), NaReason.RoleNotPlayed)
}

private fun LedgerBuilder.owed(
    group: H2SpecGroup,
    section: String,
    number: Int,
) {
    externalOnly(hs(group, section, number), ExternalReason.RowOwed)
}

private fun LedgerBuilder.rule(
    group: H2SpecGroup,
    section: String,
    number: Int,
    rule: String,
) {
    inProcess("h2", hs(group, section, number), rfcId(rule))
}

private fun LedgerBuilder.to(
    group: H2SpecGroup,
    section: String,
    numbers: IntRange,
    row: (Int) -> CaseId,
) {
    for (n in numbers) inProcess("h2", hs(group, section, n), row(n))
}
