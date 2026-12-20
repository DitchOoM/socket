package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.Method
import com.ditchoom.http.first
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.http.valueText
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.handler.codec.http.HttpMessage
import io.netty.handler.codec.http.HttpRequestDecoder
import io.netty.handler.codec.http.HttpResponseDecoder
import io.netty.util.ReferenceCountUtil
import okhttp3.internal.http.StatusLine
import okhttp3.internal.http1.HeadersReader
import java.lang.management.ManagementFactory

/**
 * Head-parser throughput against baselines, interleaved (each block runs every parser once, in a rotated order) and
 * reported as median [min–max] ns per head and bytes allocated per head. Not a test: run through h1BenchClasspath.
 *
 * What each row does per head, from the same bytes:
 * - ours: read the head, decide framing, look Content-Length up; values stay views (lazy).
 * - ours+strings: the same, then build every name and value as a String (what the baselines hand out).
 * - netty: HttpRequestDecoder / HttpResponseDecoder in an EmbeddedChannel over a wrapped (uncopied) ByteBuf.
 * - okhttp: (responses only; OkHttp has no request parser) StatusLine.parse + HeadersReader over an okio.Buffer filled
 *   from the bytes (the fill is a copy OkHttp's socket read also makes).
 */
private val request =
    "POST /api/v1/items?page=2 HTTP/1.1\r\nHost: api.example.com\r\nUser-Agent: Mozilla/5.0 (X11; Linux x86_64)\r\n" +
        "Accept: application/json, text/plain, */*\r\nAccept-Language: en-US,en;q=0.9\r\nAccept-Encoding: gzip, deflate, br\r\n" +
        "Content-Type: application/json\r\nContent-Length: 0\r\nCookie: session=abc123; theme=dark\r\nX-Request-Id: 7f3c\r\n" +
        "X-Forwarded-For: 203.0.113.7\r\nConnection: keep-alive\r\n\r\n"

private val response =
    "HTTP/1.1 200 OK\r\nDate: Sat, 05 Dec 2026 10:00:00 GMT\r\nContent-Type: application/json\r\nContent-Length: 0\r\n" +
        "Cache-Control: no-store\r\nServer: nginx\r\nVary: Accept-Encoding\r\nStrict-Transport-Security: max-age=63072000\r\n" +
        "X-Trace: 1\r\n\r\n"

private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
private var sink = 0L

private fun wire(text: String): PlatformBuffer {
    val b = BufferFactory.managed().allocate(text.length.bytes)
    for (c in text) b.writeByte(c.code.toByte())
    b.resetForRead()
    return b
}

private class Row(
    val name: String,
    val op: () -> Unit,
) {
    val ns = ArrayList<Double>()
    val bytes = ArrayList<Double>()
}

private fun rows(
    text: String,
    isRequest: Boolean,
): List<Row> {
    val raw = text.encodeToByteArray()
    val ours = wire(text)
    val requests = RequestParser(HeadLimits.Default)
    val responses = ResponseParser(HeadLimits.Default)
    val rows = ArrayList<Row>()

    fun oursOp(strings: Boolean) {
        ours.position(0)
        if (isRequest) {
            sink +=
                requests.parse(ours, { -1 }, { head ->
                    var n =
                        head.fields.first(FieldNames.ContentLength, { it }, { -1 }) +
                            head.framing.fold({ 0 }, { it.toIntClamped() }, { 1 }, { 2 }, { 3 })
                    if (strings) {
                        for (i in 0 until head.fields.size) {
                            n += head.fields
                                .name(i)
                                .text.length + head.fields.valueText(i).length
                        }
                    }
                    n
                }, { -2 })
        } else {
            sink +=
                responses.parse(ours, Method.Get, { -1 }, { head ->
                    var n = head.fields.first(FieldNames.ContentLength, { it }, { -1 }) + head.status.code
                    if (strings) {
                        for (i in 0 until head.fields.size) {
                            n += head.fields
                                .name(i)
                                .text.length + head.fields.valueText(i).length
                        }
                    }
                    n
                }, { -2 })
        }
    }
    rows += Row("ours") { oursOp(false) }
    rows += Row("ours+strings") { oursOp(true) }
    val channel = EmbeddedChannel(if (isRequest) HttpRequestDecoder() else HttpResponseDecoder())
    rows +=
        Row("netty") {
            channel.writeInbound(Unpooled.wrappedBuffer(raw))
            while (true) {
                val m = channel.readInbound<Any>() ?: break
                if (m is HttpMessage) sink += m.headers().size() + (m.headers().get("Content-Length")?.length ?: 0)
                ReferenceCountUtil.release(m)
            }
        }
    if (!isRequest) {
        rows +=
            Row("okhttp") {
                val source = okio.Buffer().write(raw)
                val reader = HeadersReader(source)
                val status = StatusLine.parse(reader.readLine())
                val headers = reader.readHeaders()
                sink += status.code + headers.size + (headers["Content-Length"]?.length ?: 0)
            }
    }
    return rows
}

private fun measure(
    row: Row,
    ops: Int,
) {
    val id = Thread.currentThread().id
    val a0 = threads.getThreadAllocatedBytes(id)
    val t0 = System.nanoTime()
    repeat(ops) { row.op() }
    val t1 = System.nanoTime()
    val a1 = threads.getThreadAllocatedBytes(id)
    row.ns += (t1 - t0).toDouble() / ops
    row.bytes += (a1 - a0).toDouble() / ops
}

private fun summary(values: List<Double>): String {
    val s = values.sorted()
    val median = if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    return "%.1f [%.1f–%.1f]".format(median, s.first(), s.last())
}

fun main(args: Array<String>) {
    val blocks = args.getOrNull(0)?.toInt() ?: 15
    val ops = args.getOrNull(1)?.toInt() ?: 200_000
    println("java ${System.getProperty("java.version")} (${System.getProperty("java.vm.name")}), blocks=$blocks, ops/block=$ops")
    for ((label, text, isRequest) in listOf(
        Triple("request (11 fields, ${request.length} B)", request, true),
        Triple("response (9 fields, ${response.length} B)", response, false),
    )) {
        val rows = rows(text, isRequest)
        repeat(3) { rows.forEach { r -> repeat(ops) { r.op() } } } // warm-up
        rows.forEach {
            it.ns.clear()
            it.bytes.clear()
        }
        repeat(blocks) { block -> for (k in rows.indices) measure(rows[(k + block) % rows.size], ops) }
        println(label)
        for (r in rows) println("  %-14s ns/head %-24s B/head %s".format(r.name, summary(r.ns), summary(r.bytes)))
    }
    println("sink=$sink")
}
