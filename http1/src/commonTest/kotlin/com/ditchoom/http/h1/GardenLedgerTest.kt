// Third-party notice: THIRD_PARTY_NOTICES/http-garden.md
package com.ditchoom.http.h1

import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Ledger
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.NaReason
import com.ditchoom.sansio.testkit.conformance.ledger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The HTTP Garden's findings (its TROPHIES.md, pinned by number in [gardenTrophies]) against our stack: each entry is accounted for by rows
 * written from the behaviour it describes ([gardenRows], read as a request by the server and as an answer by the client), by a row of the
 * smuggling tables, by the tests that fuzz both machines, or by the typed reason that it does not apply to a stack that forwards
 * nothing. Our rule is RFC 9112's strict one: a row that is more lenient names the rule it breaks, in [gardenDeviations].
 */
internal class GardenLedgerTest : LedgerSuite() {
    private val server = GardenServerTableTest()
    private val client = GardenClientTableTest()
    private val smuggling = ServerSmugglingTable()

    override val tables: List<ConformanceTable<*>> = listOf(server, client, smuggling)

    private val pinned = gardenTrophies.map { (group, number) -> GardenId(group, number) }

    override val ledger: Ledger =
        ledger("http-garden", pinned) {
            for (id in pinned) {
                val rows = gardenRows.filter { id in it.garden }
                val serverRows = rows.filter { it.server != null }.map { it.id }
                val clientRows = rows.filter { it.server == null && it.client != null }.map { it.id }
                when {
                    id.group == "transducer" && id.number == 23 ->
                        inProcess("h1-server-smuggling", id, CaseId.Rfc(9112, "server-smuggling", "CL.TE"))
                    id.group == "transducer" && id.number == 21 -> notApplicable(id, NaReason.RoleNotPlayed)
                    id.group == "bonus" && id.number == 3 ->
                        inProcess(
                            "garden-server",
                            id,
                            CaseId.Rfc(9112, "garden", "one byte after a chunked request"),
                        )
                    id.group == "bonus" && id.number == 4 -> notApplicable(id, NaReason.RoleNotPlayed)
                    id.group == "bonus" ->
                        inTests(
                            id,
                            "ServerFuzzTest#mutatedRequestStreamsEndTypedAndTheSameWhereverTheyAreCut",
                            "ClientFuzzTest#mutatedResponsesEndTypedAndTheSameWhereverTheyAreCut",
                        )
                    id.group == "bonus2" -> notApplicable(id, NaReason.RoleNotPlayed)
                    gardenDeviations[id] != null -> {
                        val d = gardenDeviations.getValue(id)
                        deviates("garden-server", id, d.deviation, row = d.row)
                    }
                    serverRows.size == 1 -> inProcess("garden-server", id, serverRows.single())
                    serverRows.size > 1 -> inRows("garden-server", id, serverRows)
                    clientRows.size == 1 -> inProcess("garden-client", id, clientRows.single())
                    clientRows.size > 1 -> inRows("garden-client", id, clientRows)
                    else -> notApplicable(id, NaReason.FeatureNotOffered)
                }
            }
        }

    @Test
    fun theListIsThePinnedOne() {
        assertEquals(48, pinned.count { it.group == "server" })
        assertEquals(24, pinned.count { it.group == "transducer" })
        assertEquals(5, pinned.count { it.group == "bonus" })
        assertEquals(2, pinned.count { it.group == "bonus2" })
    }

    @Test
    fun everyRowNamesFindingsThatExistAndEveryServerFindingHasARow() {
        val known = pinned.toSet()
        for (r in gardenRows) for (g in r.garden) assertTrue(g in known, "${r.name}: no such finding ${g.source}")
        for (id in pinned.filter { it.group == "server" }) assertTrue(gardenRows.any { id in it.garden }, "${id.source} has no row")
    }

    @Test
    fun everyRowThatCanBeTurnedRoundIsRunAgainstTheClientToo() {
        val noClient = gardenRows.filter { it.server != null && it.client == null }.map { it.name }
        assertEquals(
            listOf(
                "invalid chunk then a request",
                "an empty line before the request line",
                "method with a suffix of other octets",
                "method with a control octet",
                "LF between the method and the target",
                "tab between the method and the target",
                "target with a space",
                "target with a control octet",
                "target with an octet above 127",
                "target with a backslash",
                "target with a bad percent",
                "asterisk target on GET",
                "asterisk target on OPTIONS",
                "CONNECT with a path",
                "absolute target with user information",
                "absolute target with a plain host",
                "absolute target with an at sign behind its authority",
                "absolute target with a hex host",
                "absolute target with no host",
                "absolute target with an open bracket",
                "absolute target with a port too large",
                "Host field with a port too large",
                "Host field with an empty label",
                "Host field with a sub-delimiter",
                "Host field with a bracketed name",
                "CONNECT to a hex host",
                "CONNECT to a host with user information",
                "Host field with a hex last label",
                "Host field with a hex number",
                "Host field with a leading zero octet",
                "Host field with a short IPv4 form",
                "Host field with a mapped IPv4 tail with a leading zero",
                "Host field with a zone",
                "Host field with two trailing dots",
                "Host field with one trailing dot",
                "Host field with a dotted decimal address",
                "absolute target with a backslash",
                "a request after a zero length",
                "a request after a chunked body",
                "three requests",
                "a bad request after a good one",
                "one byte after a chunked request",
            ),
            noClient,
        )
    }
}

/** A finding we are more lenient on than RFC 9112: [row] is the row that holds today's behaviour and [deviation] names the rule. */
internal class GardenDeviation(
    val row: CaseId,
    val deviation: com.ditchoom.sansio.testkit.conformance.Deviation,
)
