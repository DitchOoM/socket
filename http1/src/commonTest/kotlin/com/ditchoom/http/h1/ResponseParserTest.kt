package com.ditchoom.http.h1

import com.ditchoom.http.HeadLimits
import com.ditchoom.http.Method
import kotlin.test.Test
import kotlin.test.assertEquals

class ResponseParserTest {
    private fun res(
        text: String,
        request: Method = Method.Get,
    ) = parseResponse(bytes(text), request)

    @Test
    fun noBodyFor204And304AndInterimResponses() {
        assertEquals("Framing.None", framing("HTTP/1.1 304 Not Modified\r\nContent-Length: 10\r\n\r\n"))
        assertEquals("Framing.None", framing("HTTP/1.1 100 Continue\r\n\r\n"))
        assertEquals("Framing.None", framing("HTTP/1.1 103 Early Hints\r\nLink: </s.css>; rel=preload\r\n\r\n"))
    }

    @Test
    fun switchingProtocolsAndASuccessfulConnectHandTheConnectionOver() {
        assertEquals("Framing.Switched", framing("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n"))
        assertEquals("Framing.Switched", framing("HTTP/1.1 200 Connection Established\r\nContent-Length: 4\r\n\r\n", Method.Connect))
        assertEquals("Framing.length(4)", framing("HTTP/1.1 407 Proxy Auth\r\nContent-Length: 4\r\n\r\n", Method.Connect))
    }

    @Test
    fun anInterimResponseAndTheFinalOneAreTwoHeads() {
        val data = bytes("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
        val parser = ResponseParser(HeadLimits.Default)
        val b = offer(data)
        val seen = (1..3).map { parser.parse(b, Method.Post, { "MORE" }, { "${it.status} ${it.framing}" }, { render(it) }) }
        assertEquals(listOf("100 Framing.None", "200 Framing.length(0)", "MORE"), seen)
    }

    @Test
    fun everyResponseReadsTheSameAtEveryCut() {
        for (text in listOf(
            "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nContent-Type: text/plain\r\n\r\nhello",
            "HTTP/1.1 204\r\n\r\n",
            "HTTP/1.0 200 OK\r\nConnection: keep-alive\r\nContent-Length: 0\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n",
            "HTTP/1.1 200 OK\r\nX: a\r\n b\r\n\r\n",
        )) {
            assertSameAtEveryCut(bytes(text)) { d, cuts -> feedResponse(d, cuts) }
        }
    }

    private fun framing(
        text: String,
        request: Method = Method.Get,
    ): String = ResponseParser(HeadLimits.Default).parse(offer(bytes(text)), request, { "MORE" }, { it.framing.toString() }, { render(it) })
}
