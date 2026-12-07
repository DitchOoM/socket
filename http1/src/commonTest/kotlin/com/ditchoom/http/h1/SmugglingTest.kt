package com.ditchoom.http.h1

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Request smuggling and response splitting vectors: RFC 9112 §2.2, §3, §5, §6 and §11.2, and the classic cases
 * (CL.TE, TE.CL, TE.TE obfuscations, duplicate lengths, whitespace tricks). Each is refused with the rule it breaks, at
 * every cut of the stream.
 */
class SmugglingTest {
    private fun refused(
        expected: String,
        text: String,
    ) {
        val data = bytes(text)
        assertEquals(expected, feedRequest(data, intArrayOf()), text)
        assertSameAtEveryCut(data) { d, cuts -> feedRequest(d, cuts) }
    }

    private val head = "POST / HTTP/1.1\r\nHost: h\r\n"

    @Test fun clTe() =
        refused("FAIL ContentLengthWithTransferEncoding", "${head}Content-Length: 6\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\nX")

    @Test fun teCl() =
        refused(
            "FAIL ContentLengthWithTransferEncoding",
            "${head}Transfer-Encoding: chunked\r\nContent-Length: 3\r\n\r\n8\r\nSMUGGLED\r\n0\r\n\r\n",
        )

    @Test fun duplicateDifferentLengths() = refused("FAIL InvalidContentLength", "${head}Content-Length: 4\r\nContent-Length: 6\r\n\r\n")

    @Test fun listOfDifferentLengths() = refused("FAIL InvalidContentLength", "${head}Content-Length: 4, 6\r\n\r\n")

    @Test fun signedLength() = refused("FAIL InvalidContentLength", "${head}Content-Length: +4\r\n\r\n")

    @Test fun hexLength() = refused("FAIL InvalidContentLength", "${head}Content-Length: 0x4\r\n\r\n")

    @Test fun spaceInsideLength() = refused("FAIL InvalidContentLength", "${head}Content-Length: 4 4\r\n\r\n")

    @Test fun emptyLength() = refused("FAIL InvalidContentLength", "${head}Content-Length:\r\n\r\n")

    @Test fun overflowingLength() = refused("FAIL InvalidContentLength", "${head}Content-Length: 99999999999999999999\r\n\r\n")

    @Test fun xchunked() = refused("FAIL ChunkedNotFinal", "${head}Transfer-Encoding: xchunked\r\n\r\n")

    @Test fun chunkedThenAnotherLine() =
        refused(
            "FAIL ChunkedNotFinal",
            "${head}Transfer-Encoding: chunked\r\nTransfer-Encoding: x\r\n\r\n",
        )

    @Test fun chunkedNotLast() = refused("FAIL ChunkedNotFinal", "${head}Transfer-Encoding: chunked, identity\r\n\r\n")

    @Test fun chunkedTwice() = refused("FAIL ChunkedTwice", "${head}Transfer-Encoding: chunked, chunked\r\n\r\n")

    @Test fun chunkedTwiceOverTwoLines() =
        refused(
            "FAIL ChunkedTwice",
            "${head}Transfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n\r\n",
        )

    @Test fun quotedChunked() = refused("FAIL InvalidTransferEncoding", "${head}Transfer-Encoding: \"chunked\"\r\n\r\n")

    @Test fun chunkedWithAParameter() = refused("FAIL InvalidTransferEncoding", "${head}Transfer-Encoding: chunked;x=1\r\n\r\n")

    @Test fun emptyTransferEncoding() = refused("FAIL InvalidTransferEncoding", "${head}Transfer-Encoding: ,\r\n\r\n")

    @Test fun gzipThenChunked() = refused("FAIL UnsupportedTransferCoding", "${head}Transfer-Encoding: gzip, chunked\r\n\r\n")

    @Test fun transferEncodingInHttp10() = refused("FAIL TransferEncodingInHttp10", "POST / HTTP/1.0\r\nTransfer-Encoding: chunked\r\n\r\n")

    @Test fun spaceBeforeColon() = refused("FAIL WhitespaceBeforeColon", "${head}Transfer-Encoding : chunked\r\n\r\n")

    @Test fun tabBeforeColon() = refused("FAIL WhitespaceBeforeColon", "${head}Content-Length\t: 5\r\n\r\n")

    @Test fun spaceInsideName() = refused("FAIL InvalidFieldName", "${head}Transfer Encoding: chunked\r\n\r\n")

    @Test fun lineFoldedIntoTheFirstField() =
        refused("FAIL WhitespaceBeforeFirstField", "POST / HTTP/1.1\r\n Transfer-Encoding: chunked\r\nHost: h\r\n\r\n")

    @Test fun obsFold() = refused("FAIL ObsFold", "${head}X: a\r\n Transfer-Encoding: chunked\r\n\r\n")

    @Test fun obsFoldWithTab() = refused("FAIL ObsFold", "${head}X: a\r\n\tb\r\n\r\n")

    @Test fun bareLfEndsAField() = refused("FAIL BareLf", "${head}X: X\nTransfer-Encoding: chunked\r\n\r\n")

    @Test fun bareLfEndsTheHead() = refused("FAIL BareLf", "${head}\n")

    @Test fun bareLfEndsTheRequestLine() = refused("FAIL BareLf", "GET / HTTP/1.1\nHost: h\r\n\r\n")

    @Test fun bareCrInAValue() = refused("FAIL BareCr", "${head}X: a\rTransfer-Encoding: chunked\r\n\r\n")

    @Test fun bareCrInAName() = refused("FAIL BareCr", "${head}X\r: a\r\n\r\n")

    @Test fun nulInAValue() = refused("FAIL InvalidFieldValue", "${head}X: a\u0000b\r\n\r\n")

    @Test fun deleteInAValue() = refused("FAIL InvalidFieldValue", "${head}X: a\u007Fb\r\n\r\n")

    @Test fun nonAsciiInAName() = refused("FAIL InvalidFieldName", "${head}Ü: a\r\n\r\n")

    @Test fun emptyName() = refused("FAIL InvalidFieldName", "$head: a\r\n\r\n")

    @Test fun lineWithoutColon() = refused("FAIL InvalidFieldName", "${head}Transfer-Encoding chunked\r\n\r\n")

    @Test fun missingHost() = refused("FAIL MissingHost", "GET / HTTP/1.1\r\n\r\n")

    @Test fun twoHosts() = refused("FAIL DuplicateHost", "GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n")

    @Test fun hostWithUserinfo() = refused("FAIL InvalidHost", "GET / HTTP/1.1\r\nHost: user@h\r\n\r\n")

    @Test fun hostWithAPath() = refused("FAIL InvalidHost", "GET / HTTP/1.1\r\nHost: h/x\r\n\r\n")

    @Test fun twoSpacesAfterTheMethod() = refused("FAIL InvalidRequestLine", "GET  / HTTP/1.1\r\nHost: h\r\n\r\n")

    @Test fun tabAsSeparator() = refused("FAIL InvalidMethod", "GET\t/ HTTP/1.1\r\nHost: h\r\n\r\n")

    @Test fun spaceInTheTarget() = refused("FAIL InvalidVersion", "GET /a b HTTP/1.1\r\nHost: h\r\n\r\n")

    @Test fun fragmentInTheTarget() = refused("FAIL InvalidTarget", "GET /a#b HTTP/1.1\r\nHost: h\r\n\r\n")

    @Test fun brokenPercentEncoding() = refused("FAIL InvalidTarget", "GET /a%zz HTTP/1.1\r\nHost: h\r\n\r\n")

    @Test fun nonAsciiTarget() = refused("FAIL InvalidTarget", "GET /é HTTP/1.1\r\nHost: h\r\n\r\n")

    @Test fun asteriskWithGet() = refused("FAIL InvalidTarget", "GET * HTTP/1.1\r\nHost: h\r\n\r\n")

    @Test fun connectToAPath() = refused("FAIL InvalidTarget", "CONNECT /x HTTP/1.1\r\nHost: h\r\n\r\n")

    @Test fun connectWithoutPort() = refused("FAIL InvalidTarget", "CONNECT h HTTP/1.1\r\nHost: h\r\n\r\n")

    @Test fun lowerCaseVersion() = refused("FAIL InvalidVersion", "GET / http/1.1\r\nHost: h\r\n\r\n")

    @Test fun twoDigitMinorVersion() = refused("FAIL InvalidVersion", "GET / HTTP/1.10\r\nHost: h\r\n\r\n")

    @Test fun http09RequestLine() = refused("FAIL InvalidRequestLine", "GET /\r\n\r\n")

    @Test fun http2RequestLine() = refused("FAIL UnsupportedVersion", "GET / HTTP/2.0\r\nHost: h\r\n\r\n")

    @Test fun http2Preface() = refused("FAIL UnsupportedVersion", "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n")

    @Test fun trailingSpaceAfterVersion() = refused("FAIL InvalidRequestLine", "GET / HTTP/1.1 \r\nHost: h\r\n\r\n")

    @Test fun controlInTheMethod() = refused("FAIL InvalidMethod", "G\u0001T / HTTP/1.1\r\nHost: h\r\n\r\n")
}
