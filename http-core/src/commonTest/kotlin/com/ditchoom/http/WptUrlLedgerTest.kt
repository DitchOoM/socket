// Third-party notice: THIRD_PARTY_NOTICES/wpt-url.md
package com.ditchoom.http

import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Deviation
import com.ditchoom.sansio.testkit.conformance.Ledger
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.NaReason
import com.ditchoom.sansio.testkit.conformance.ledger
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * web-platform-tests' url/resources against what OUR stack promises (docs/docs/http/urls.md): an `http` or `https` URL in RFC 3986 syntax,
 * the host as RFC 3986 and the URL Standard's host rules agree on it, the target as written. Every case of its four data files is
 * accounted for: a row of [WptUrlTableTest] or [WptToAsciiTableTest] (the verdict names what we make of it, or the typed [Why] we refuse), a
 * pinned deviation (the row holds today's behaviour, [wptUrlDeviations]), or a typed reason that it does not apply (the setters of a URL
 * object: our URLs are immutable; a base that is not an http URL: a `Location` is resolved against the URL it answered).
 */
internal class WptUrlLedgerTest : LedgerSuite() {
    override val tables: List<ConformanceTable<*>> = listOf(WptUrlTableTest(), WptToAsciiTableTest())

    private val setterIds = WptUrlVectors.setterSections.flatMap { (section, n) -> (1..n).map { WptId("setters_tests/$section", it) } }

    override val ledger: Ledger =
        ledger("wpt-url", wptUrls.map { it.id } + wptHosts.map { it.id } + setterIds) {
            for (v in wptUrls) {
                val pin = wptUrlDeviations[v.number]
                when {
                    v.expected() == null -> notApplicable(v.id, NaReason.FeatureNotOffered)
                    pin != null ->
                        deviates(
                            "wpt-url",
                            v.id,
                            Deviation("${pin.fault.rfc}; ours: ${pin.fault.observed}", pin.fault.required, "${v.expected()}"),
                        )
                    else -> inProcess("wpt-url", v.id)
                }
            }
            for (h in wptHosts) {
                val pin = wptHostDeviations[h.number]
                if (pin != null) {
                    deviates(
                        "wpt-toascii",
                        h.id,
                        Deviation("${pin.fault.rfc}; ours: ${pin.fault.observed}", pin.fault.required, "${h.expected()}"),
                    )
                } else {
                    inProcess("wpt-toascii", h.id)
                }
            }
            for (id in setterIds) notApplicable(id, NaReason.FeatureNotOffered)
        }

    /** The data is the pinned commit's: a regenerated file with other cases fails here until the rows and the counts are reviewed. */
    @Test
    fun theListIsThePinnedOne() {
        assertEquals(987, wptUrls.size)
        assertEquals(87, wptHosts.size)
        assertEquals(284, setterIds.size)
        assertEquals(
            PINNED_CHECKSUM,
            wptUrls.fold(17) { h, v -> 31 * h + v.input.hashCode() + 7 * (v.base?.hashCode() ?: 0) } +
                wptHosts.fold(3) { h, v -> 31 * h + v.input.hashCode() },
        )
    }

    /** Information only: how the cases of urltestdata.json and toascii.json come out, for the report. */
    @Test
    fun theCasesByResult() {
        val rows = wptUrls.mapNotNull { v -> v.expected()?.let { v to it } }
        val accepted = rows.filter { it.second is UrlVerdict.Accepts && wptUrlDeviations[it.first.number] == null }
        val keptAsWritten = accepted.count { (v, e) -> v.base == null && (e as UrlVerdict.Accepts).target != v.pathname + v.search }
        val byWhy = rows.mapNotNull { (it.second as? UrlVerdict.Refuses)?.why }.groupingBy { it }.eachCount()
        val byFault = wptUrlDeviations.values.groupingBy { it.fault }.eachCount()
        val hostFaults = wptHostDeviations.values.groupingBy { it.fault }.eachCount()
        println(
            "wpt urltestdata: ${wptUrls.size} cases: ${accepted.size} accepted " +
                "($keptAsWritten with the target as written, not normalised), ${byWhy.values.sum()} refused by $byWhy, " +
                "${wptUrlDeviations.size} pinned deviations $byFault, ${wptUrls.size - rows.size} not applicable; " +
                "toascii: ${wptHosts.size} cases, ${wptHostDeviations.size} pinned deviations $hostFaults",
        )
    }

    private companion object {
        const val PINNED_CHECKSUM = 1018741607
    }
}
