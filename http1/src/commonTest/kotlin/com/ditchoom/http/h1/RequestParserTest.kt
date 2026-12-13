package com.ditchoom.http.h1

import com.ditchoom.http.HeadLimits
import kotlin.test.Test
import kotlin.test.assertEquals

class RequestParserTest {
    private fun req(text: String) = parseRequest(bytes(text))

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
