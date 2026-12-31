package com.ditchoom.http.h1

import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A request to a proxy carries an absolute-form target (RFC 9112 §3.2.2: `GET http://example.com/a HTTP/1.1`), which a client that dials
 * a proxy for a plain-http origin needs. The writer takes the target as it is, so `RequestHead` needs no new field for it.
 */
class AbsoluteFormTargetTest {
    @Test
    fun anAbsoluteFormTargetIsWrittenAsTheRequestLineHasIt() {
        val client = H1Client(H1Settings.Default, testMemory)
        client.send(requestHead(Method.Get, "http://example.com/a?b=1", "host" to "example.com"), MessageContent.None, NoAnswerEvents)
        val h = MachineHarness(client)
        h.room(4096)
        val wire = h.written()
        assertTrue(wire.startsWith("GET http://example.com/a?b=1 HTTP/1.1\r\n"), "request line: ${wire.take(60)}")
        assertTrue(wire.contains("host: example.com\r\n"), "host field: $wire")
    }
}

private object NoAnswerEvents : com.ditchoom.http.ResponseEvents<ReceivedResponse> {
    override fun head(response: ReceivedResponse) = Unit

    override fun piece(content: com.ditchoom.buffer.pool.ByteSegments) = content.close()

    override fun ended(
        end: com.ditchoom.outcome.End,
        trailers: com.ditchoom.sansio.Fields,
    ) = Unit
}
