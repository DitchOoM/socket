package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.Method
import com.ditchoom.sansio.testkit.conformance.ExaminedBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A line arriving a byte at a time is searched for its end once, not again from its start with each arrival: the bytes a parser
 * looks at (an [ExaminedBuffer] counts them) grow with the line, not with its square. The same bytes offered whole and cut at
 * every byte are looked at about as often.
 */
class LineResumeTest {
    private fun wireOf(text: String) =
        BufferFactory.managed().allocate(text.length.bytes).also {
            for (c in text) it.writeByte(c.code.toByte())
            it.resetForRead()
        }

    /** The bytes [step] looked at over [text] offered whole, and offered one byte longer at a time, and what each ended as. */
    private fun examined(
        text: String,
        step: (ExaminedBuffer) -> String,
    ): Pair<Pair<Long, String>, Pair<Long, String>> {
        val whole = ExaminedBuffer(wireOf(text))
        val wholeEnd = step(whole)
        val wholeBytes = whole.take()
        val buffer = wireOf(text)
        val seen = ExaminedBuffer(buffer)
        var total = 0L
        var ended = ""
        for (limit in 1..text.length) {
            buffer.setLimit(limit)
            ended = step(seen)
            total += seen.take()
            if (ended != "MORE") break
        }
        return (wholeBytes to wholeEnd) to (total to ended)
    }

    private fun linear(
        label: String,
        line: (Int) -> String,
        step: (ExaminedBuffer) -> String,
        done: String,
    ) {
        val sizes = listOf(2_000, 4_000, 8_000)
        val cut =
            sizes.map { n ->
                examined(line(n), step).also { (w, c) -> assertEquals(done to done, w.second to c.second, "$label $n") }
            }
        for ((i, n) in sizes.withIndex()) {
            val (whole, byByte) = cut[i]
            assertTrue(
                byByte.first <= whole.first * 2 + 64,
                "$label $n: ${byByte.first} bytes looked at one at a time, ${whole.first} offered whole",
            )
        }
        // Doubling the line must not much more than double what is looked at (a quadratic parser quadruples it).
        for (i in 1 until sizes.size) {
            val ratio = cut[i].second.first.toDouble() / cut[i - 1].second.first
            assertTrue(
                ratio < 2.3,
                "$label: ${sizes[i - 1]} to ${sizes[i]} bytes took ${cut[i - 1].second.first} to ${cut[i].second.first} looked-at bytes (x$ratio)",
            )
        }
    }

    @Test
    fun aRequestHeadFieldLineIsSearchedForItsEndOnce() {
        val parser = RequestParser(HeadLimits.Default)
        linear(
            "request field line",
            { n -> "GET / HTTP/1.1\r\nHost: h\r\nX-Long: " + "a".repeat(n) + "\r\n\r\n" },
            { b -> parser.parse(b, { "MORE" }, { "DONE" }, { "FAIL" }) },
            "DONE",
        )
    }

    @Test
    fun aRequestLineIsSearchedForItsEndOnce() {
        val parser = RequestParser(HeadLimits.Default)
        linear(
            "request line",
            { n -> "GET /" + "a".repeat(n) + " HTTP/1.1\r\nHost: h\r\n\r\n" },
            { b -> parser.parse(b, { "MORE" }, { "DONE" }, { "FAIL" }) },
            "DONE",
        )
    }

    @Test
    fun aResponseHeadFieldLineIsSearchedForItsEndOnce() {
        val parser = ResponseParser(HeadLimits.Default)
        linear(
            "response field line",
            { n -> "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nX-Long: " + "a".repeat(n) + "\r\n\r\n" },
            { b -> parser.parse(b, Method.Get, { "MORE" }, { "DONE" }, { "FAIL" }) },
            "DONE",
        )
    }

    @Test
    fun aChunkSizeLineIsSearchedForItsEndOnce() {
        val decoder = ChunkedDecoder(HeadLimits.Default)
        linear(
            "chunk size line",
            { n -> "1;" + "a".repeat(n / 2) + "\r\nx\r\n0\r\n\r\n" },
            { b ->
                var out = ""
                while (out.isEmpty()) {
                    out =
                        decoder.decode(
                            b,
                            data = { n ->
                                b.position(b.position() + n)
                                ""
                            },
                            more = { "MORE" },
                            done = { "DONE" },
                            failed = { "FAIL" },
                        )
                }
                out
            },
            "DONE",
        )
    }

    @Test
    fun aTrailerLineIsSearchedForItsEndOnce() {
        val decoder = ChunkedDecoder(HeadLimits.Default)
        linear(
            "trailer line",
            { n -> "0\r\nX-Long: " + "a".repeat(n) + "\r\n\r\n" },
            { b ->
                decoder.decode(b, data = { "" }, more = { "MORE" }, done = { "DONE" }, failed = { "FAIL" })
            },
            "DONE",
        )
    }
}
