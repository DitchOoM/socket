package com.ditchoom.http.h1

import com.ditchoom.buffer.bytes
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.Method
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Response smuggling and desync vectors against the client connection: each must end the exchange and the connection
 * with its own typed failure, the same at every split of the bytes, and nothing after it may reach a later request.
 * The request-side vectors (a server reading requests) are [SmugglingTest]'s, on the request parser.
 */
class ClientSmugglingTest {
    private val get = requestHead(Method.Get, "/", "Host" to "h")
    private val small = H1Settings.Default.withHeadLimits(HeadLimits.Default.withMaxHeadBytes(128.bytes).withMaxFields(4))

    private fun refused(
        expected: String,
        response: String,
        settings: H1Settings = H1Settings.Default,
        upgrade: Boolean = false,
        exchangeFinishedFirst: Boolean = false,
    ) {
        val request = if (upgrade) requestHead(Method.Get, "/", "Host" to "h", "Upgrade" to "websocket") else get
        val out = assertSameAtEverySplit(Case(expected, request, response, settings = settings, upgrade = upgrade))
        val verdict = out.substringAfterLast("end(")
        assertTrue(verdict.contains(expected), "$expected: the connection ended $verdict\n$out")
        val exchange = out.substringAfter("exchange ").substringBefore(";")
        if (exchangeFinishedFirst) {
            assertTrue(exchange.startsWith("PeerFinished"), "$expected: the answered exchange ended $exchange\n$out")
        } else {
            assertTrue(exchange.contains(expected), "$expected: the exchange ended $exchange\n$out")
        }
        assertTrue(!out.contains("above opened"), "$expected: a refused response reached the machine above\n$out")
    }

    @Test
    fun contentLengthAndTransferEncodingTogether() {
        refused("ContentLengthWithTransferEncoding", "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n")
        refused("ContentLengthWithTransferEncoding", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 4\r\n\r\n0\r\n\r\n")
        refused("ContentLengthWithTransferEncoding", "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nTransfer-Encoding: identity\r\n\r\n")
    }

    @Test
    fun contentLengthsThatDisagreeOrAreNotACount() {
        refused("InvalidContentLength", "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nContent-Length: 5\r\n\r\nabcde")
        refused("InvalidContentLength", "HTTP/1.1 200 OK\r\nContent-Length: 4, 5\r\n\r\nabcde")
        refused("InvalidContentLength", "HTTP/1.1 200 OK\r\nContent-Length: +4\r\n\r\nabcd")
        refused("InvalidContentLength", "HTTP/1.1 200 OK\r\nContent-Length: -1\r\n\r\n")
        refused("InvalidContentLength", "HTTP/1.1 200 OK\r\nContent-Length: 0x10\r\n\r\n")
        refused("InvalidContentLength", "HTTP/1.1 200 OK\r\nContent-Length: 99999999999999999999\r\n\r\n")
        refused("InvalidContentLength", "HTTP/1.1 200 OK\r\nContent-Length:\r\n\r\n")
    }

    @Test
    fun transferEncodingsThisSideCannotUndoOrThatChunkTwice() {
        refused("UnsupportedTransferCoding", "HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip\r\n\r\nxx")
        refused("UnsupportedTransferCoding", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nTransfer-Encoding: gzip\r\n\r\n0\r\n\r\n")
        refused("UnsupportedTransferCoding", "HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip, chunked\r\n\r\n0\r\n\r\n")
        refused("ChunkedTwice", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked, chunked\r\n\r\n0\r\n\r\n")
        refused("InvalidTransferEncoding", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked;q=1\r\n\r\n0\r\n\r\n")
        refused("InvalidTransferEncoding", "HTTP/1.1 200 OK\r\nTransfer-Encoding: ,\r\n\r\n0\r\n\r\n")
        refused("TransferEncodingInHttp10", "HTTP/1.0 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n")
    }

    @Test
    fun lineFoldingAndStrayLineEnds() {
        refused("ObsFold", "HTTP/1.1 200 OK\r\nX: a\r\n b\r\nContent-Length: 0\r\n\r\n")
        refused("WhitespaceBeforeFirstField", "HTTP/1.1 200 OK\r\n Content-Length: 0\r\n\r\n")
        refused("BareLf", "HTTP/1.1 200 OK\nContent-Length: 0\r\n\r\n")
        refused("BareLf", "HTTP/1.1 200 OK\r\nContent-Length: 0\n\r\n")
        refused("BareCr", "HTTP/1.1 200 OK\r\nX: a\rb\r\nContent-Length: 0\r\n\r\n")
        refused("WhitespaceBeforeColon", "HTTP/1.1 200 OK\r\nContent-Length : 5\r\n\r\nabcde")
        refused("InvalidFieldName", "HTTP/1.1 200 OK\r\nCon[tent: 1\r\n\r\n")
        refused("InvalidFieldValue", "HTTP/1.1 200 OK\r\nX: a\u0000b\r\nContent-Length: 0\r\n\r\n")
    }

    @Test
    fun statusLinesThatAreNotHttp11() {
        refused("InvalidStatusLine", "HTTP/1.1 99 Low\r\n\r\n")
        refused("InvalidStatusLine", "HTTP/1.1 2000 OK\r\n\r\n")
        refused("InvalidStatusLine", "http/1.1 200 OK\r\n\r\n")
        refused("UnsupportedVersion", "HTTP/2.0 200 OK\r\n\r\n")
    }

    @Test
    fun chunkedFramingThatIsNotChunked() {
        val chunked = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
        refused("InvalidChunkSize", "${chunked}zz\r\nab\r\n0\r\n\r\n")
        refused("InvalidChunkSize", "${chunked}1000000000000000\r\n")
        refused("InvalidChunkSize", "$chunked-1\r\n")
        refused("InvalidChunkExtension", "${chunked}2;=x\r\nab\r\n0\r\n\r\n")
        refused("MissingChunkDataEnd", "${chunked}2\r\nabc\r\n0\r\n\r\n")
        refused("BareLf", "${chunked}2\nab\r\n0\r\n\r\n")
        refused("ObsFold", "${chunked}0\r\nX: a\r\n b\r\n\r\n")
        refused("Overrun", chunked + "1;" + "a".repeat(5000) + "\r\nx\r\n0\r\n\r\n")
    }

    @Test
    fun headsPastTheirBoundsAreRefusedBeforeTheyAreHeld() {
        refused("Overrun", "HTTP/1.1 200 OK\r\nX: " + "a".repeat(200) + "\r\n\r\n", small)
        refused("Overrun", "HTTP/1.1 200 OK\r\nA: 1\r\nB: 1\r\nC: 1\r\nD: 1\r\nE: 1\r\n\r\n", small)
        refused("Overrun", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\nA: 1\r\nB: 1\r\nC: 1\r\nD: 1\r\nE: 1\r\n\r\n", small)
    }

    @Test
    fun responsesNobodyAskedFor() {
        // Response queue poisoning: a second answer, or bytes past a body, must never become the next request's answer.
        refused(
            "UnexpectedResponse",
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nokHTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nevil",
            exchangeFinishedFirst = true,
        )
        refused("UnexpectedResponse", "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nxy", exchangeFinishedFirst = true)
        refused("UnexpectedResponse", "HTTP/1.1 204 No Content\r\n\r\n\r\n", exchangeFinishedFirst = true)
        refused(
            "UnexpectedResponse",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\nHTTP/1.1 200 OK\r\n\r\n",
            exchangeFinishedFirst = true,
        )
        refused("UnrequestedSwitch", "HTTP/1.1 101 Switching Protocols\r\nUpgrade: h2c\r\n\r\nPRI")
    }
}
