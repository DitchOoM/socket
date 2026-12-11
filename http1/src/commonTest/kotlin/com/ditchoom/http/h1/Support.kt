package com.ditchoom.http.h1

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.Method
import com.ditchoom.http.valueText
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields

/** The ASCII (ISO-8859-1) bytes of [text]. */
fun bytes(text: String): ByteArray = ByteArray(text.length) { text[it].code.toByte() }

/**
 * A buffer whose readable bytes are [data] at `[from, to)`, placed behind [PAD] bytes of junk with the position after
 * them, so a parser that confuses absolute and relative indices reads the junk.
 */
fun offer(
    data: ByteArray,
    from: Int = 0,
    to: Int = data.size,
): ReadBuffer {
    val b = BufferFactory.managed().allocate((PAD + (to - from)).bytes)
    repeat(PAD) { b.writeByte('#'.code.toByte()) }
    b.writeBytes(data, from, to - from)
    b.resetForRead()
    b.position(PAD)
    return b
}

const val PAD = 3

fun render(fields: Fields): String = (0 until fields.size).joinToString("") { "[${fields.name(it).text}=${fields.valueText(it)}]" }

fun render(failed: End.Broke): String =
    when (failed) {
        is H1Violation -> "FAIL ${failed.path.substringAfterLast('/')}"
        is End.Overrun -> "OVER ${failed.which} ${failed.bound}"
        else -> "FAIL? $failed"
    }

fun render(head: ReceivedRequest): String =
    "REQ ${head.method} ${head.target} ${head.version} ${head.targetForm} ${render(head.fields)} ${head.framing} ${head.persistence} " +
        "bytes=${head.headBytes}"

fun render(head: ReceivedResponse): String =
    "RES ${head.version} ${head.status} '${head.reasonText()}' ${render(head.fields)} ${head.framing} ${head.persistence} " +
        "bytes=${head.headBytes}"

/** One parse of [data] in a single offer, rendered with how many bytes it consumed. */
fun parseRequest(
    data: ByteArray,
    limits: HeadLimits = HeadLimits.Default,
): String = feedRequest(data, intArrayOf(), limits)

/**
 * Feeds [data] to one request parser as a stream cut at [cuts] (increasing offsets): each offer holds every byte not
 * consumed yet up to the next cut, the way a link offers unread bytes again. Answers the last outcome, and fails when a
 * cut answered anything but MORE or the same outcome.
 */
fun feedRequest(
    data: ByteArray,
    cuts: IntArray,
    limits: HeadLimits = HeadLimits.Default,
): String {
    val parser = RequestParser(limits)
    var outcome = "MORE"
    for (end in cuts + data.size) {
        val b = offer(data, 0, end)
        outcome =
            parser.parse(
                b,
                more = {
                    check(b.position() == PAD) { "MORE consumed ${b.position() - PAD} bytes" }
                    "MORE"
                },
                head = { "${render(it)} consumed=${b.position() - PAD}" },
                failed = { render(it) },
            )
        if (outcome != "MORE") return outcome + (if (end == data.size) "" else " @cut")
    }
    return outcome
}

fun parseResponse(
    data: ByteArray,
    request: Method = Method.Get,
    limits: HeadLimits = HeadLimits.Default,
): String = feedResponse(data, intArrayOf(), request, limits)

fun feedResponse(
    data: ByteArray,
    cuts: IntArray,
    request: Method = Method.Get,
    limits: HeadLimits = HeadLimits.Default,
): String {
    val parser = ResponseParser(limits)
    var outcome = "MORE"
    for (end in cuts + data.size) {
        val b = offer(data, 0, end)
        outcome =
            parser.parse(
                b,
                request,
                more = {
                    check(b.position() == PAD) { "MORE consumed ${b.position() - PAD} bytes" }
                    "MORE"
                },
                head = { "${render(it)} consumed=${b.position() - PAD}" },
                failed = { render(it) },
            )
        if (outcome != "MORE") return outcome + (if (end == data.size) "" else " @cut")
    }
    return outcome
}

/** The outcome must not depend on where the stream was cut: every single cut, and byte-by-byte. */
fun assertSameAtEveryCut(
    data: ByteArray,
    parse: (ByteArray, IntArray) -> String,
) {
    val whole = parse(data, intArrayOf())
    for (k in 1 until data.size) {
        val cut = parse(data, intArrayOf(k)).removeSuffix(" @cut")
        kotlin.test.assertEquals(whole, cut, "cut at $k of ${data.size}")
    }
    val each = parse(data, IntArray(data.size - 1) { it + 1 }).removeSuffix(" @cut")
    kotlin.test.assertEquals(whole, each, "byte by byte")
}

/** Decodes a chunked body fed as a stream cut at [cuts]; renders content, trailers, or the failure. */
fun feedChunked(
    data: ByteArray,
    cuts: IntArray,
    limits: HeadLimits = HeadLimits.Default,
): String {
    val decoder = ChunkedDecoder(limits)
    val content = StringBuilder()
    var consumed = 0
    for (end in cuts + data.size) {
        while (true) {
            val b = offer(data, consumed, end)
            val outcome =
                decoder.decode(
                    b,
                    data = { n ->
                        repeat(n) { content.append((b.readByte().toInt() and 0xFF).toChar()) }
                        "DATA"
                    },
                    more = { "MORE" },
                    done = { "DONE ${render(it)}" },
                    failed = { render(it) },
                )
            consumed += b.position() - PAD
            if (outcome == "MORE") break
            if (outcome != "DATA") return "content='$content' $outcome rest=${data.size - consumed}"
        }
    }
    return "content='$content' MORE"
}
