package com.ditchoom.http.h1

import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script

/**
 * Request smuggling and response splitting vectors: RFC 9112 section 2.2, 3, 5, 6 and 11.2, and the classic cases (CL.TE, TE.CL,
 * TE.TE obfuscations, duplicate lengths, whitespace tricks). Each row is refused by the request parser with the rule it
 * breaks, at every cut of the stream.
 */
internal class SmugglingTable : ConformanceTable<ParseOutcome>("h1-request-smuggling") {
    override val workBudget get() = WorkBudget(base = 16, perByte = 3)

    private class Row(
        val name: String,
        val rule: String,
        val text: String,
    )

    private val head = "POST / HTTP/1.1\r\nHost: h\r\n"

    private val rows =
        listOf(
            Row("clTe", "ContentLengthWithTransferEncoding", "${head}Content-Length: 6\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\nX"),
            Row(
                "teCl",
                "ContentLengthWithTransferEncoding",
                "${head}Transfer-Encoding: chunked\r\nContent-Length: 3\r\n\r\n8\r\nSMUGGLED\r\n0\r\n\r\n",
            ),
            Row("duplicateDifferentLengths", "InvalidContentLength", "${head}Content-Length: 4\r\nContent-Length: 6\r\n\r\n"),
            Row("listOfDifferentLengths", "InvalidContentLength", "${head}Content-Length: 4, 6\r\n\r\n"),
            Row("signedLength", "InvalidContentLength", "${head}Content-Length: +4\r\n\r\n"),
            Row("hexLength", "InvalidContentLength", "${head}Content-Length: 0x4\r\n\r\n"),
            Row("spaceInsideLength", "InvalidContentLength", "${head}Content-Length: 4 4\r\n\r\n"),
            Row("emptyLength", "InvalidContentLength", "${head}Content-Length:\r\n\r\n"),
            Row("overflowingLength", "InvalidContentLength", "${head}Content-Length: 99999999999999999999\r\n\r\n"),
            Row("xchunked", "ChunkedNotFinal", "${head}Transfer-Encoding: xchunked\r\n\r\n"),
            Row("chunkedThenAnotherLine", "ChunkedNotFinal", "${head}Transfer-Encoding: chunked\r\nTransfer-Encoding: x\r\n\r\n"),
            Row("chunkedNotLast", "ChunkedNotFinal", "${head}Transfer-Encoding: chunked, identity\r\n\r\n"),
            Row("chunkedTwice", "ChunkedTwice", "${head}Transfer-Encoding: chunked, chunked\r\n\r\n"),
            Row("chunkedTwiceOverTwoLines", "ChunkedTwice", "${head}Transfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n\r\n"),
            Row("quotedChunked", "InvalidTransferEncoding", "${head}Transfer-Encoding: \"chunked\"\r\n\r\n"),
            Row("chunkedWithAParameter", "InvalidTransferEncoding", "${head}Transfer-Encoding: chunked;x=1\r\n\r\n"),
            Row("emptyTransferEncoding", "InvalidTransferEncoding", "${head}Transfer-Encoding: ,\r\n\r\n"),
            Row("gzipThenChunked", "UnsupportedTransferCoding", "${head}Transfer-Encoding: gzip, chunked\r\n\r\n"),
            Row("transferEncodingInHttp10", "TransferEncodingInHttp10", "POST / HTTP/1.0\r\nTransfer-Encoding: chunked\r\n\r\n"),
            Row("spaceBeforeColon", "WhitespaceBeforeColon", "${head}Transfer-Encoding : chunked\r\n\r\n"),
            Row("tabBeforeColon", "WhitespaceBeforeColon", "${head}Content-Length\t: 5\r\n\r\n"),
            Row("spaceInsideName", "InvalidFieldName", "${head}Transfer Encoding: chunked\r\n\r\n"),
            Row(
                "lineFoldedIntoTheFirstField",
                "WhitespaceBeforeFirstField",
                "POST / HTTP/1.1\r\n Transfer-Encoding: chunked\r\nHost: h\r\n\r\n",
            ),
            Row("obsFold", "ObsFold", "${head}X: a\r\n Transfer-Encoding: chunked\r\n\r\n"),
            Row("obsFoldWithTab", "ObsFold", "${head}X: a\r\n\tb\r\n\r\n"),
            Row("bareLfEndsAField", "BareLf", "${head}X: X\nTransfer-Encoding: chunked\r\n\r\n"),
            Row("bareLfEndsTheHead", "BareLf", "${head}\n"),
            Row("bareLfEndsTheRequestLine", "BareLf", "GET / HTTP/1.1\nHost: h\r\n\r\n"),
            Row("bareCrInAValue", "BareCr", "${head}X: a\rTransfer-Encoding: chunked\r\n\r\n"),
            Row("bareCrInAName", "BareCr", "${head}X\r: a\r\n\r\n"),
            Row("nulInAValue", "InvalidFieldValue", "${head}X: a\u0000b\r\n\r\n"),
            Row("deleteInAValue", "InvalidFieldValue", "${head}X: a\u007Fb\r\n\r\n"),
            Row("nonAsciiInAName", "InvalidFieldName", "${head}Ü: a\r\n\r\n"),
            Row("emptyName", "InvalidFieldName", "$head: a\r\n\r\n"),
            Row("lineWithoutColon", "InvalidFieldName", "${head}Transfer-Encoding chunked\r\n\r\n"),
            Row("missingHost", "MissingHost", "GET / HTTP/1.1\r\n\r\n"),
            Row("twoHosts", "DuplicateHost", "GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n"),
            Row("hostWithUserinfo", "InvalidHost", "GET / HTTP/1.1\r\nHost: user@h\r\n\r\n"),
            Row("hostWithAPath", "InvalidHost", "GET / HTTP/1.1\r\nHost: h/x\r\n\r\n"),
            Row("twoSpacesAfterTheMethod", "InvalidRequestLine", "GET  / HTTP/1.1\r\nHost: h\r\n\r\n"),
            Row("tabAsSeparator", "InvalidMethod", "GET\t/ HTTP/1.1\r\nHost: h\r\n\r\n"),
            Row("spaceInTheTarget", "InvalidVersion", "GET /a b HTTP/1.1\r\nHost: h\r\n\r\n"),
            Row("fragmentInTheTarget", "InvalidTarget", "GET /a#b HTTP/1.1\r\nHost: h\r\n\r\n"),
            Row("brokenPercentEncoding", "InvalidTarget", "GET /a%zz HTTP/1.1\r\nHost: h\r\n\r\n"),
            Row("nonAsciiTarget", "InvalidTarget", "GET /é HTTP/1.1\r\nHost: h\r\n\r\n"),
            Row("asteriskWithGet", "InvalidTarget", "GET * HTTP/1.1\r\nHost: h\r\n\r\n"),
            Row("connectWithLength", "ContentOnConnect", "CONNECT h:443 HTTP/1.1\r\nHost: h:443\r\nContent-Length: 10\r\n\r\nblarfcicle"),
            Row("connectWithZeroLength", "ContentOnConnect", "CONNECT h:443 HTTP/1.1\r\nHost: h:443\r\nContent-Length: 0\r\n\r\n"),
            Row(
                "connectWithChunked",
                "ContentOnConnect",
                "CONNECT h:443 HTTP/1.1\r\nHost: h:443\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
            ),
            Row(
                "connectWithBoth",
                "ContentOnConnect",
                "CONNECT h:443 HTTP/1.1\r\nHost: h:443\r\nContent-Length: 4\r\nTransfer-Encoding: chunked\r\n\r\n",
            ),
            Row("connectHttp10WithLength", "ContentOnConnect", "CONNECT h:443 HTTP/1.0\r\nContent-Length: 10\r\n\r\nblarfcicle"),
            Row("connectToAPath", "InvalidTarget", "CONNECT /x HTTP/1.1\r\nHost: h\r\n\r\n"),
            Row("connectWithoutPort", "InvalidTarget", "CONNECT h HTTP/1.1\r\nHost: h\r\n\r\n"),
            Row("lowerCaseVersion", "InvalidVersion", "GET / http/1.1\r\nHost: h\r\n\r\n"),
            Row("twoDigitMinorVersion", "InvalidVersion", "GET / HTTP/1.10\r\nHost: h\r\n\r\n"),
            Row("http09RequestLine", "InvalidRequestLine", "GET /\r\n\r\n"),
            Row("http2RequestLine", "UnsupportedVersion", "GET / HTTP/2.0\r\nHost: h\r\n\r\n"),
            Row("http2Preface", "UnsupportedVersion", "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"),
            Row("trailingSpaceAfterVersion", "InvalidRequestLine", "GET / HTTP/1.1 \r\nHost: h\r\n\r\n"),
            Row("controlInTheMethod", "InvalidMethod", "G\u0001T / HTTP/1.1\r\nHost: h\r\n\r\n"),
        )

    override val cases: List<Case<ParseOutcome>> =
        rows.map { Case(CaseId.Rfc(9112, "smuggling", it.name), script { peer(wire(it.text)) }, ParseOutcome.Refused(it.rule)) }

    override fun observe(
        case: Case<ParseOutcome>,
        steps: List<Step>,
    ): ParseOutcome = requestOutcome(steps)
}
