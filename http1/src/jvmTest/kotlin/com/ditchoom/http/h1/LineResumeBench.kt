package com.ditchoom.http.h1

import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.HeadLimits

/**
 * Parse throughput of whole messages and of messages fed a byte at a time, for an old-versus-new A/B of the line scans.
 * Not a test: run through h1BenchClasspath, `LineResumeBenchKt <rounds> <millis per row>`; one line per row,
 * `row<TAB>ns per message`, from this JVM. A runner interleaves old and new jars and takes medians.
 */
private val head =
    "POST /api/v1/items?page=2 HTTP/1.1\r\nHost: api.example.com\r\nUser-Agent: Mozilla/5.0 (X11; Linux x86_64)\r\n" +
        "Accept: application/json, text/plain, */*\r\nAccept-Language: en-US,en;q=0.9\r\nAccept-Encoding: gzip, deflate, br\r\n" +
        "Content-Type: application/json\r\nContent-Length: 0\r\nCookie: session=abc123; theme=dark\r\nX-Request-Id: 7f3c\r\n" +
        "X-Forwarded-For: 203.0.113.7\r\nConnection: keep-alive\r\n\r\n"

private val longField = "GET / HTTP/1.1\r\nHost: h\r\nX-Long: " + "a".repeat(8000) + "\r\n\r\n"

private val chunked =
    buildString {
        repeat(16) { append("100\r\n").append("x".repeat(256)).append("\r\n") }
        append("0\r\n\r\n")
    }

private val chunkedLongExtension = "1;" + "a".repeat(4000) + "\r\nx\r\n0\r\n\r\n"

private var sink = 0L

private fun wire(text: String): PlatformBuffer {
    val b = BufferFactory.managed().allocate(text.length.bytes)
    for (c in text) b.writeByte(c.code.toByte())
    b.resetForRead()
    return b
}

private class LineRow(
    val name: String,
    val op: () -> Unit,
)

private fun headRow(
    name: String,
    text: String,
    byByte: Boolean,
): LineRow {
    val buffer = wire(text)
    val parser = RequestParser(HeadLimits.Default)
    return LineRow(name) {
        buffer.position(0)
        if (!byByte) {
            buffer.setLimit(text.length)
            sink += parser.parse(buffer, { -1 }, { it.headBytes }, { -2 })
        } else {
            for (limit in 1..text.length) {
                buffer.setLimit(limit)
                sink += parser.parse(buffer, { -1 }, { it.headBytes }, { -2 })
            }
        }
    }
}

private fun chunkedRow(
    name: String,
    text: String,
    byByte: Boolean,
): LineRow {
    val buffer = wire(text)
    val decoder = ChunkedDecoder(HeadLimits.Default)

    fun drain() {
        while (true) {
            val step = decoder.decode(buffer, { n -> buffer.position(buffer.position() + n).let { 1 } }, { 0 }, { 2 }, { 3 })
            sink += step
            if (step == 0 || step >= 2) return
        }
    }
    return LineRow(name) {
        buffer.position(0)
        if (!byByte) {
            buffer.setLimit(text.length)
            drain()
        } else {
            for (limit in 1..text.length) {
                buffer.setLimit(limit)
                drain()
            }
        }
    }
}

private fun measure(
    row: LineRow,
    millis: Long,
): Double {
    val warm = System.nanoTime() + millis * 1_000_000
    while (System.nanoTime() < warm) row.op()
    var ops = 0L
    val t0 = System.nanoTime()
    val end = t0 + millis * 1_000_000
    var now = t0
    while (now < end) {
        row.op()
        ops++
        now = System.nanoTime()
    }
    return (now - t0).toDouble() / ops
}

fun main(args: Array<String>) {
    val millis = args.getOrNull(0)?.toLong() ?: 700L
    val rows =
        listOf(
            headRow("head whole (11 fields, 380 B)", head, false),
            headRow("head byte at a time", head, true),
            headRow("8000 B field line byte at a time", longField, true),
            chunkedRow("chunked whole (16 x 256 B)", chunked, false),
            chunkedRow("chunked byte at a time", chunked, true),
            chunkedRow("4000 B chunk extension byte at a time", chunkedLongExtension, true),
        )
    for (row in rows) println("${row.name}\t${"%.0f".format(measure(row, millis))}")
    if (sink == 42L) println("unreachable $sink")
}
