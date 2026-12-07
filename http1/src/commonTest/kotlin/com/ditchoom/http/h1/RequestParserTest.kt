package com.ditchoom.http.h1

import com.ditchoom.http.HeadLimits
import kotlin.test.Test
import kotlin.test.assertEquals

class RequestParserTest {
    private fun req(text: String) = parseRequest(bytes(text))

    @Test
    fun theOriginFormExampleOfRfc9112Section321() {
        assertEquals(
            "REQ GET /where?q=now HTTP/1.1 Origin [host=www.example.org] Framing.None KeepAlive bytes=52 consumed=52",
            req("GET /where?q=now HTTP/1.1\r\nHost: www.example.org\r\n\r\n"),
        )
    }

    @Test
    fun theAbsoluteFormExampleOfSection322() {
        assertEquals(
            "REQ GET http://www.example.org/pub/WWW/TheProject.html HTTP/1.1 Absolute [host=www.example.org] Framing.None " +
                "KeepAlive bytes=86 consumed=86",
            req("GET http://www.example.org/pub/WWW/TheProject.html HTTP/1.1\r\nHost: www.example.org\r\n\r\n"),
        )
    }

    @Test
    fun theAuthorityFormExampleOfSection323() {
        assertEquals(
            "REQ CONNECT www.example.com:80 HTTP/1.1 Authority [host=www.example.com:80] Framing.None KeepAlive bytes=65 consumed=65",
            req("CONNECT www.example.com:80 HTTP/1.1\r\nHost: www.example.com:80\r\n\r\n"),
        )
    }

    @Test
    fun theAsteriskFormExampleOfSection324() {
        assertEquals(
            "REQ OPTIONS * HTTP/1.1 Asterisk [host=www.example.org:8001] Framing.None KeepAlive bytes=50 consumed=50",
            req("OPTIONS * HTTP/1.1\r\nHost: www.example.org:8001\r\n\r\n"),
        )
    }

    @Test
    fun fieldValuesLoseTheirOptionalWhitespaceAndKeepTheirInnerSpaces() {
        assertEquals(
            "REQ POST /a HTTP/1.1 Origin [host=h][content-length=5][x-custom=a  b][accept=] Framing.length(5) KeepAlive bytes=79 consumed=79",
            req("POST /a HTTP/1.1\r\nHost: h\r\nContent-Length:5\r\nX-Custom: \t a  b \t\r\nAccept:   \r\n\r\nhello"),
        )
    }

    @Test
    fun anUnregisteredMethodIsATokenAndItsTargetTakesTheOriginForm() {
        assertEquals(
            "REQ PROPFIND /x HTTP/1.1 Origin [host=h] Framing.None KeepAlive bytes=33 consumed=33",
            req("PROPFIND /x HTTP/1.1\r\nHost: h\r\n\r\n"),
        )
    }

    @Test
    fun emptyLinesBeforeTheRequestLineAreIgnored() {
        assertEquals(
            "REQ GET / HTTP/1.1 Origin [host=h] Framing.None KeepAlive bytes=31 consumed=31",
            req("\r\n\r\nGET / HTTP/1.1\r\nHost: h\r\n\r\n"),
        )
    }

    @Test
    fun http10NeedsNoHostAndClosesUnlessAskedToKeepAlive() {
        assertEquals("REQ GET / HTTP/1.0 Origin  Framing.None Close bytes=18 consumed=18", req("GET / HTTP/1.0\r\n\r\n"))
        assertEquals(
            "REQ GET / HTTP/1.0 Origin [connection=Keep-Alive] Framing.None KeepAlive bytes=42 consumed=42",
            req("GET / HTTP/1.0\r\nConnection: Keep-Alive\r\n\r\n"),
        )
    }

    @Test
    fun connectionCloseAmongOtherOptionsCloses() {
        assertEquals(
            "REQ GET / HTTP/1.1 Origin [host=h][connection=upgrade, close] Framing.None Close bytes=55 consumed=55",
            req("GET / HTTP/1.1\r\nHost: h\r\nConnection: upgrade, close\r\n\r\n"),
        )
    }

    @Test
    fun chunkedAloneIsChunkedWhateverItsCase() {
        assertEquals(
            "REQ POST / HTTP/1.1 Origin [host=h][transfer-encoding=CHUNKED] Framing.Chunked KeepAlive bytes=56 consumed=56",
            req("POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: CHUNKED\r\n\r\n"),
        )
    }

    @Test
    fun equalContentLengthsReadAsOne() {
        assertEquals(
            "REQ POST / HTTP/1.1 Origin [host=h][content-length=3, 3][content-length=3] Framing.length(3) KeepAlive bytes=69 consumed=69",
            req("POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 3, 3\r\nContent-Length: 3\r\n\r\n"),
        )
    }

    @Test
    fun pipelinedRequestsAreReadOneAfterAnother() {
        val data = bytes("GET /1 HTTP/1.1\r\nHost: h\r\n\r\nGET /2 HTTP/1.1\r\nHost: h\r\n\r\n")
        val parser = RequestParser(HeadLimits.Default)
        val b = offer(data)
        val first = parser.parse(b, { "MORE" }, { it.target.text }, { render(it) })
        val second = parser.parse(b, { "MORE" }, { it.target.text }, { render(it) })
        val third = parser.parse(b, { "MORE" }, { it.target.text }, { render(it) })
        assertEquals(listOf("/1", "/2", "MORE"), listOf(first, second, third))
        assertEquals(data.size + PAD, b.position())
    }

    @Test
    fun everyExampleReadsTheSameAtEveryCut() {
        for (text in listOf(
            "GET /where?q=now HTTP/1.1\r\nHost: www.example.org\r\n\r\n",
            "\r\nPOST /a HTTP/1.1\r\nHost: h\r\nContent-Length:5\r\nX-Custom: \t a  b \t\r\n\r\nhello",
            "CONNECT www.example.com:80 HTTP/1.1\r\nHost: www.example.com:80\r\n\r\n",
            "POST / HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: gzip, chunked\r\n\r\n",
            "POST / HTTP/1.1\r\nHost: h\r\nContent-Length: 1\r\nTransfer-Encoding: chunked\r\n\r\n",
            "GET / HTTP/1.1\r\nHost: h\r\nX: a\nY: b\r\n\r\n",
        )) {
            assertSameAtEveryCut(bytes(text)) { d, cuts -> feedRequest(d, cuts) }
        }
    }
}
