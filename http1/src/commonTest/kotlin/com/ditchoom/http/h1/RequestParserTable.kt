package com.ditchoom.http.h1

import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.http.Method
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script

/** The request parser (RFC 9112 section 3 and its examples), one row per example, each at every cut of its bytes. */
internal class RequestParserTable : ConformanceTable<ParseOutcome>("h1-request-parser") {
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
                "theOriginFormExampleOfRfc9112Section321",
                "REQ GET /where?q=now HTTP/1.1 Origin [host=www.example.org] Framing.None KeepAlive bytes=52 consumed=52",
                "GET /where?q=now HTTP/1.1\r\nHost: www.example.org\r\n\r\n",
            ),
            Row(
                "theAbsoluteFormExampleOfSection322",
                "REQ GET http://www.example.org/pub/WWW/TheProject.html HTTP/1.1 Absolute [host=www.example.org] Framing.None " +
                    "KeepAlive bytes=86 consumed=86",
                "GET http://www.example.org/pub/WWW/TheProject.html HTTP/1.1\r\nHost: www.example.org\r\n\r\n",
            ),
            Row(
                "theAuthorityFormExampleOfSection323",
                "REQ CONNECT www.example.com:80 HTTP/1.1 Authority [host=www.example.com:80] Framing.None KeepAlive bytes=65 consumed=65",
                "CONNECT www.example.com:80 HTTP/1.1\r\nHost: www.example.com:80\r\n\r\n",
            ),
            Row(
                "theAsteriskFormExampleOfSection324",
                "REQ OPTIONS * HTTP/1.1 Asterisk [host=www.example.org:8001] Framing.None KeepAlive bytes=50 consumed=50",
                "OPTIONS * HTTP/1.1\r\nHost: www.example.org:8001\r\n\r\n",
            ),
            Row(
                "fieldValuesLoseTheirOptionalWhitespaceAndKeepTheirInnerSpaces",
                "REQ POST /a HTTP/1.1 Origin [host=h][content-length=5][x-custom=a  b][accept=] Framing.length(5) KeepAlive bytes=79 consumed=79",
                "POST /a HTTP/1.1\r\nHost: h\r\nContent-Length:5\r\nX-Custom: \t a  b \t\r\nAccept:   \r\n\r\nhello",
            ),
            Row(
                "anUnregisteredMethodIsATokenAndItsTargetTakesTheOriginForm",
                "REQ PROPFIND /x HTTP/1.1 Origin [host=h] Framing.None KeepAlive bytes=33 consumed=33",
                "PROPFIND /x HTTP/1.1\r\nHost: h\r\n\r\n",
            ),
            Row(
                "emptyLinesBeforeTheRequestLineAreIgnored",
                "REQ GET / HTTP/1.1 Origin [host=h] Framing.None KeepAlive bytes=31 consumed=31",
                "\r\n\r\nGET / HTTP/1.1\r\nHost: h\r\n\r\n",
            ),
            Row(
                "http10NeedsNoHostAndClosesUnlessAskedToKeepAlive#1",
                "REQ GET / HTTP/1.0 Origin  Framing.None Close bytes=18 consumed=18",
                "GET / HTTP/1.0\r\n\r\n",
            ),
            Row(
                "http10NeedsNoHostAndClosesUnlessAskedToKeepAlive#2",
                "REQ GET / HTTP/1.0 Origin [connection=Keep-Alive] Framing.None KeepAlive bytes=42 consumed=42",
                "GET / HTTP/1.0\r\nConnection: Keep-Alive\r\n\r\n",
            ),
            Row(
                "connectionCloseAmongOtherOptionsCloses",
                "REQ GET / HTTP/1.1 Origin [host=h][connection=upgrade, close] Framing.None Close bytes=55 consumed=55",
                "GET / HTTP/1.1\r\nHost: h\r\nConnection: upgrade, close\r\n\r\n",
            ),
            Row(
                "chunkedAloneIsChunkedWhateverItsCase",
                "REQ POST / HTTP/1.1 Origin [host=h][transfer-encoding=CHUNKED] Framing.Chunked KeepAlive bytes=56 consumed=56",
                "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: CHUNKED\r\n\r\n",
            ),
            Row(
                "equalContentLengthsReadAsOne",
                "REQ POST / HTTP/1.1 Origin [host=h][content-length=3, 3][content-length=3] Framing.length(3) KeepAlive bytes=69 consumed=69",
                "POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 3, 3\r\nContent-Length: 3\r\n\r\n",
            ),
        )

    private val byId: Map<CaseId, Row> = rows.associateBy { CaseId.Rfc(9112, "request-parser", it.name) }

    override val cases: List<Case<ParseOutcome>> =
        rows.map { Case(CaseId.Rfc(9112, "request-parser", it.name), script { peer(wire(it.text)) }, parseOutcomeOf(it.expected)) }

    override fun observe(
        case: Case<ParseOutcome>,
        steps: List<Step>,
    ): ParseOutcome = requestOutcome(steps)
}
