package com.ditchoom.http.h1

import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Split
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script
import kotlin.test.assertEquals

private const val LONG = 3000

private fun rule(what: String) = CaseId.Rfc(9112, "long line", what)

/**
 * Lines far longer than any one arrival, each read whole and a byte at a time: the messages are the same however the peer cuts
 * them, and the bytes the parser looks at stay linear in the line (the table's [workBudget], metered by what it examined), so a
 * parser that searches a growing line from its start at every arrival goes over it.
 */
internal abstract class LongLinesTable(
    name: String,
    private val rows: List<Pair<CaseId, String>>,
) : ConformanceTable<WireTrace>(name) {
    final override val workBudget get() = WorkBudget(base = 40, perByte = 8)

    // The whole run is the reference: a cut that changes what the parser hands up is a defect of the cut.
    final override val cases: List<Case<WireTrace>> by lazy {
        rows.map { (id, text) ->
            val steps = script { peer(wire(text)) }
            Case(id, steps, trace(steps.played(Split.Whole)).also { assertEquals(WireEnd.Accepted, it.end, "$id is accepted whole") })
        }
    }

    // A cut inside a line this long is the same cut at any offset, so whole and byte by byte are the runs that tell.
    final override fun splitsOf(case: Case<WireTrace>): List<Split> = listOf(Split.Whole, Split.ByteByByte)

    final override fun observe(
        case: Case<WireTrace>,
        steps: List<Step>,
    ): WireTrace = trace(steps)

    abstract fun trace(steps: List<Step>): WireTrace
}

private val head = "POST / HTTP/1.1\r\nHost: h\r\n"
private val chunkedHead = "${head}Transfer-Encoding: chunked\r\n\r\n"
private val filler = "a".repeat(LONG)

internal class ServerLongLinesTable :
    LongLinesTable(
        "h1-server-long-lines",
        listOf(
            rule("a field value of $LONG bytes") to "${head}Content-Length: 0\r\nX: $filler\r\n\r\n",
            rule("a request target of $LONG bytes") to "GET /$filler HTTP/1.1\r\nHost: h\r\n\r\n",
            rule("a chunk-size line with an extension of $LONG bytes") to "${chunkedHead}5;e=$filler\r\nhello\r\n0\r\n\r\n",
            rule("a trailer field of $LONG bytes") to "${chunkedHead}5\r\nhello\r\n0\r\nT: $filler\r\n\r\n",
        ),
    ) {
    override fun trace(steps: List<Step>) = serverTrace(steps)
}

internal class ClientLongLinesTable :
    LongLinesTable(
        "h1-client-long-lines",
        listOf(
            rule("a reason phrase of $LONG bytes") to "HTTP/1.1 200 $filler\r\nContent-Length: 2\r\n\r\nok",
            rule("a field value of $LONG bytes in a response") to "HTTP/1.1 200 OK\r\nX: $filler\r\nContent-Length: 2\r\n\r\nok",
            rule("a chunk-size line with an extension of $LONG bytes in a response") to
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5;e=$filler\r\nhello\r\n0\r\n\r\n",
            rule("a trailer field of $LONG bytes in a response") to
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\nT: $filler\r\n\r\n",
        ),
    ) {
    override fun trace(steps: List<Step>) = clientTrace(steps)
}
