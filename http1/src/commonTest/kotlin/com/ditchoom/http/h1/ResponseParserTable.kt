package com.ditchoom.http.h1

import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.http.Method
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script

/** The response parser (RFC 9112 section 4 and 6.3), one row per example, each at every cut of its bytes. */
internal class ResponseParserTable : ConformanceTable<ParseOutcome>("h1-response-parser") {
    override val workBudget get() = WorkBudget(base = 16, perByte = 3)

    private class Row(
        val name: String,
        val expected: String,
        val text: String,
        val request: Method = Method.Get,
    )

    private val rows =
        listOf(
            Row(
                "aLengthDelimitedResponse",
                "RES HTTP/1.1 200 'OK' [content-length=5][content-type=text/plain] Framing.length(5) KeepAlive bytes=64 consumed=64",
                "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nContent-Type: text/plain\r\n\r\nhello",
            ),
            Row(
                "withoutLengthTheBodyRunsUntilClose",
                "RES HTTP/1.1 200 'OK' [x=y] Framing.UntilClose Close bytes=25 consumed=25",
                "HTTP/1.1 200 OK\r\nx: y\r\n\r\n",
            ),
            Row(
                "theReasonPhraseIsOptionalAndItsSpaceToo#1",
                "RES HTTP/1.1 204 '' [] Framing.None KeepAlive bytes=17 consumed=17".replace(" []", " "),
                "HTTP/1.1 204 \r\n\r\n",
            ),
            Row(
                "theReasonPhraseIsOptionalAndItsSpaceToo#2",
                "RES HTTP/1.1 204 '' [] Framing.None KeepAlive bytes=16 consumed=16".replace(" []", " "),
                "HTTP/1.1 204\r\n\r\n",
            ),
            Row(
                "noBodyForHeadWhateverTheFieldsSay",
                "RES HTTP/1.1 200 'OK' [content-length=99][transfer-encoding=chunked] Framing.None KeepAlive bytes=67 consumed=67",
                "HTTP/1.1 200 OK\r\nContent-Length: 99\r\nTransfer-Encoding: chunked\r\n\r\n",
                Method.Head,
            ),
            Row(
                "refusedResponses#1",
                "FAIL ContentLengthWithTransferEncoding",
                "HTTP/1.1 200 OK\r\nContent-Length: 1\r\nTransfer-Encoding: chunked\r\n\r\n",
            ),
            Row("refusedResponses#2", "FAIL UnsupportedTransferCoding", "HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip\r\n\r\n"),
            Row("refusedResponses#3", "FAIL UnsupportedTransferCoding", "HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip, chunked\r\n\r\n"),
            Row("refusedResponses#4", "FAIL TransferEncodingInHttp10", "HTTP/1.0 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"),
            Row("refusedResponses#5", "FAIL InvalidContentLength", "HTTP/1.1 200 OK\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\n"),
            Row("refusedResponses#6", "FAIL InvalidStatusLine", "HTTP/1.1 99 Low\r\n\r\n"),
            Row("refusedResponses#7", "FAIL InvalidStatusLine", "HTTP/1.1 600 High\r\n\r\n"),
            Row("refusedResponses#8", "FAIL InvalidStatusLine", "HTTP/1.1 2OO OK\r\n\r\n"),
            Row("refusedResponses#9", "FAIL InvalidStatusLine", "HTTP/1.1  200 OK\r\n\r\n"),
            Row("refusedResponses#10", "FAIL InvalidStatusLine", "HTTP/1.1 200OK\r\n\r\n"),
            Row("refusedResponses#11", "FAIL InvalidStatusLine", "ICY 200 OK\r\n\r\n"),
            Row("refusedResponses#12", "FAIL InvalidStatusLine", "\r\nHTTP/1.1 200 OK\r\n\r\n"),
            Row("refusedResponses#13", "FAIL UnsupportedVersion", "HTTP/2.0 200 OK\r\n\r\n"),
            Row("refusedResponses#14", "FAIL BareCr", "HTTP/1.1 200 O\rK\r\n\r\n"),
            Row("refusedResponses#15", "FAIL ObsFold", "HTTP/1.1 200 OK\r\nX: a\r\n b\r\n\r\n"),
            Row("refusedResponses#16", "FAIL WhitespaceBeforeColon", "HTTP/1.1 200 OK\r\nX : a\r\n\r\n"),
        )

    private val byId: Map<CaseId, Row> = rows.associateBy { CaseId.Rfc(9112, "response-parser", it.name) }

    override val cases: List<Case<ParseOutcome>> =
        rows.map { Case(CaseId.Rfc(9112, "response-parser", it.name), script { peer(wire(it.text)) }, parseOutcomeOf(it.expected)) }

    override fun observe(
        case: Case<ParseOutcome>,
        steps: List<Step>,
    ): ParseOutcome = responseOutcome(steps, byId.getValue(case.id).request)
}
