// Third-party notice: THIRD_PARTY_NOTICES/wpt-url.md
package com.ditchoom.http.client

import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Ledger
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.ledger
import com.ditchoom.sansio.testkit.conformance.script
import kotlin.test.Test
import kotlin.test.assertEquals

/** A case of web-platform-tests' `percent-encoding.json`: its 1-based number. */
private class PercentId(
    val number: Int,
) : CaseId.External {
    override val suite: String get() = "wpt-percent-encoding"
    override val source: String = "PercentId($number)"

    override fun equals(other: Any?): Boolean = other is PercentId && other.source == source

    override fun hashCode(): Int = source.hashCode()

    override fun toString(): String = source
}

/** What our query encoding makes of a text: the octets the URL Standard makes, or the same with the octets RFC 3986 does not allow encoded too. */
private sealed interface Encoded {
    class SameAsBrowsers(
        val text: String,
    ) : Encoded {
        override fun equals(other: Any?): Boolean = other is SameAsBrowsers && other.text == text

        override fun hashCode(): Int = text.hashCode()

        override fun toString(): String = "SameAsBrowsers($text)"
    }

    /** Browsers leave `\` and `|` raw in a query; RFC 3986 allows neither, so we write them %5C and %7C. */
    class EncodesMore(
        val text: String,
    ) : Encoded {
        override fun equals(other: Any?): Boolean = other is EncodesMore && other.text == text

        override fun hashCode(): Int = text.hashCode()

        override fun toString(): String = "EncodesMore($text)"
    }
}

private class Wpt(
    val number: Int,
    val input: String,
    val output: String,
) {
    val id = PercentId(number)
    val expected: Encoded =
        if (output.any { it == '\\' || it == '|' }) {
            Encoded.EncodesMore(output.replace("\\", "%5C").replace("|", "%7C"))
        } else {
            Encoded.SameAsBrowsers(output)
        }
}

private val vectors =
    WptPercentEncodingVectors.records.mapIndexed { i, r -> Wpt(i + 1, r.substringBefore('\uE000'), r.substringAfter('\uE000')) }

/** The query encoding of a request target (`RequestDraft`): every case of percent-encoding.json, in UTF-8, the one encoding we write. */
internal class WptPercentEncodingTableTest : ConformanceTable<Any>("wpt-percent-encoding") {
    private val byId = vectors.associateBy { it.id }

    override val cases: List<Case<Any>> = vectors.map { Case(it.id, script { }, it.expected) }

    override fun observe(
        case: Case<Any>,
        steps: List<Step>,
    ): Any {
        val v = byId.getValue(case.id as PercentId)
        val out = StringBuilder()
        percentEncode(v.input, out, ::keptInQuery)
        val text = out.toString()
        return if (v.output.any { it == '\\' || it == '|' }) Encoded.EncodesMore(text) else Encoded.SameAsBrowsers(text)
    }
}

internal class WptPercentEncodingLedgerTest : LedgerSuite() {
    override val tables: List<ConformanceTable<*>> = listOf(WptPercentEncodingTableTest())

    override val ledger: Ledger =
        ledger("wpt-percent-encoding", vectors.map { it.id }) {
            for (v in vectors) inProcess("wpt-percent-encoding", v.id)
        }

    @Test
    fun theListIsThePinnedOne() {
        assertEquals(8, vectors.size)
    }
}
