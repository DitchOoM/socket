@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.http.h1

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldHiding
import com.ditchoom.http.valueBytes
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet

// What a recorded HTTP/1.1 connection says of the secret fields it reads and writes (FieldHiding). Nothing of it runs without a recording.

/** Hides the secret values of the head, or the trailers, that begin at [from] of the offered bytes. */
@ExperimentalHttpApi
internal fun FieldHiding.On.hideHead(
    input: Inlet,
    from: Int,
) {
    val _ = hideSection(input, from)
}

/**
 * Hides the values of secret fields in the head or the trailers that begin at [from] of the offered bytes, as far as they arrived: line by
 * line, so half a value is hidden too, whatever the parser thinks of the head. Answers where the bytes after its empty line begin, or the end of the offer.
 */
@ExperimentalHttpApi
private fun FieldHiding.On.hideSection(
    input: Inlet,
    from: Int,
): Int {
    val b = input.bytes
    val limit = b.limit()
    var at = from
    var hidden = false
    while (at < limit) {
        var end = at
        while (end < limit && b[end].toInt() != LF) end++
        val text = if (end > at && end < limit && b[end - 1].toInt() == CR) end - 1 else end
        if (text == at && end < limit) return end + 1
        if (!isBlank(b, at)) {
            var colon = at
            while (colon < text && b[colon].toInt() != ':'.code) colon++
            var nameEnd = colon
            while (nameEnd > at && isBlank(b, nameEnd - 1)) nameEnd--
            hidden = colon < text && hides(b, at, nameEnd)
            if (hidden) hideValue(input, colon + 1, text, end < limit)
        } else if (hidden) {
            // A folded line goes on with the value before it (the parser refuses it, but it arrived).
            hideValue(input, at, text, end < limit)
        }
        at = end + 1
    }
    return limit
}

/** Hides every line of a secret field in what the offer has left, for a connection that failed: nobody says any more what those bytes are. */
@ExperimentalHttpApi
internal fun FieldHiding.On.hideUnread(input: Inlet) {
    var at = input.bytes.position()
    while (at < input.bytes.limit()) at = hideSection(input, at)
}

/** The blanks around the value stay, and what makes it malformed: a replay must read the line as this side did. A line still to come has no end. */
private fun hideValue(
    input: Inlet,
    from: Int,
    to: Int,
    whole: Boolean,
) {
    val b = input.bytes
    var start = from
    while (start < to && isBlank(b, start)) start++
    var end = to
    while (whole && end > start && isBlank(b, end - 1)) end--
    for (i in start..end) {
        if (i < end && !isControl(b[i].toInt() and 0xFF)) continue
        if (i > start) input.readSecret(start, i)
        start = i + 1
    }
}

private fun isControl(octet: Int): Boolean = (octet < 0x20 && octet != '\t'.code) || octet == 0x7F

private fun isBlank(
    b: ReadBuffer,
    at: Int,
): Boolean = b[at].toInt() == ' '.code || b[at].toInt() == '\t'.code

/** Says, as `[from, to)` of the buffer, which of the octets written are the values of secret fields: the lines of [fields], written from [from]. */
@ExperimentalHttpApi
internal inline fun FieldHiding.On.hideLines(
    fields: Fields,
    from: Int,
    secret: (from: Int, to: Int) -> Unit,
) {
    var at = from
    for (i in 0 until fields.size) {
        val name = fields.name(i).text
        val length = fields.valueBytes(i) { _, start, end -> end - start }
        at += name.length + 2
        if (length > 0 && hides(name)) secret(at, at + length)
        at += length + 2
    }
}

private const val LF = 10
private const val CR = 13
