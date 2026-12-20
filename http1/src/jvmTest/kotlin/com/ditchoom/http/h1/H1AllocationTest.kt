package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.Method
import com.ditchoom.http.first
import com.ditchoom.http.h1.testkit.wire
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Reading a head, deciding its framing, looking fields up by name and removing the chunked coding allocate nothing per
 * message, per field or per chunk once warm: known names are constants, values stay offsets into the bytes read. Each
 * round is measured on its own and the smallest must be 0 B (a JIT compile request charges one round, a per-message
 * allocation charges every round).
 */
class H1AllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val factory = BufferFactory.managed()
    private var sink = 0L

    private fun wire(text: String): ReadBuffer {
        val b = factory.allocate(text.length.bytes)
        for (c in text) b.writeByte(c.code.toByte())
        b.resetForRead()
        return b
    }

    // A browser-shaped request: well-known names, two unknown ones, a cookie, a body length.
    private val request =
        wire(
            "POST /api/v1/items?page=2 HTTP/1.1\r\nHost: api.example.com\r\nUser-Agent: Mozilla/5.0 (X11; Linux x86_64)\r\n" +
                "Accept: application/json, text/plain, */*\r\nAccept-Language: en-US,en;q=0.9\r\nAccept-Encoding: gzip, deflate, br\r\n" +
                "Content-Type: application/json\r\nContent-Length: 2\r\nCookie: session=abc123; theme=dark\r\nX-Request-Id: 7f3c\r\n" +
                "X-Forwarded-For: 203.0.113.7\r\nConnection: keep-alive\r\n\r\n",
        )
    private val response =
        wire(
            "HTTP/1.1 200 OK\r\nDate: Sat, 05 Dec 2026 10:00:00 GMT\r\nContent-Type: application/json\r\nContent-Length: 2\r\n" +
                "Cache-Control: no-store\r\nX-Trace: 1\r\n\r\n",
        )
    private val chunked = wire("4\r\nWiki\r\n5;ext=1\r\npedia\r\nE\r\n in\r\n\r\nchunks.\r\n0\r\nX-Sum: 9\r\n\r\n")

    private val requests = RequestParser(HeadLimits.Default)
    private val responses = ResponseParser(HeadLimits.Default)
    private val decoder = ChunkedDecoder(HeadLimits.Default)

    private fun message() {
        request.position(0)
        sink +=
            requests.parse(
                request,
                { -1L },
                { head ->
                    head.framing.fold({ 0L }, { it.inWholeBytes }, { 1L }, { 2L }, { 3L }) +
                        head.fields.first(FieldNames.Cookie, { it.toLong() }, { -1L }) +
                        head.fields.first(FieldNames.of("x-request-id"), { it.toLong() }, { -1L }) +
                        head.method.token.length + head.persistence.ordinal
                },
                { -2L },
            )
        response.position(0)
        sink += responses.parse(response, Method.Get, { -1L }, { it.status.code.toLong() + it.fields.size }, { -2L })
        chunked.position(0)
        while (true) {
            val step = decoder.decode(chunked, { it.toLong() }, { -1L }, { -3L - it.size }, { -2L })
            if (step < 0) {
                sink += step
                break
            }
            sink += step
        }
    }

    private val unknownName = FieldNames.of("x-request-id")

    @Test
    fun theSteadyStatePathAllocatesNothing() {
        // Sanity: the work measured is the work described.
        assertEquals(1L, requests.parse(request.also { it.position(0) }, { -1L }, { if (it.fields.size == 11) 1L else 0L }, { -2L }))
        assertEquals(unknownName, FieldNames.of("X-Request-Id"))
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().id
        val perRound =
            LongArray(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(id)
                round()
                threads.getThreadAllocatedBytes(id) - before
            }
        assertEquals(0L, perRound.min(), "bytes per round of $PER_ROUND messages: ${perRound.toList()}")
    }

    private fun round() {
        repeat(PER_ROUND) { message() }
    }

    private companion object {
        const val WARM_UP = 400
        const val ROUNDS = 8
        const val PER_ROUND = 1_000
    }
}
