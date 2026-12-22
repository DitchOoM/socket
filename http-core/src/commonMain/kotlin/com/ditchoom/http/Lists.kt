package com.ditchoom.http

import com.ditchoom.buffer.ReadBuffer
import kotlin.jvm.JvmInline

/** How a scan of a field value ended. */
@InternalHttpApi
@ExperimentalHttpApi
@JvmInline
public value class Scan private constructor(
    private val raw: Int,
) {
    override fun toString(): String = if (raw == 0) "Scan.Complete" else "Scan.Malformed"

    public companion object {
        /** Every element was handed out. */
        public val Complete: Scan = Scan(0)

        /** The value broke the grammar (an unterminated quoted-string, an octet a field value may not hold). */
        public val Malformed: Scan = Scan(1)
    }
}

/**
 * Hands [element] each element of the list (`#element`, RFC 9110 §5.6.1) in [buffer] at `[from, to)`, as `[start, end)`
 * with the optional whitespace around it trimmed. Commas inside a quoted-string do not split; empty elements are
 * skipped, as a recipient must. Reads by index; the position is not moved; allocates nothing.
 */
@InternalHttpApi
@ExperimentalHttpApi
public inline fun forEachListElement(
    buffer: ReadBuffer,
    from: Int,
    to: Int,
    element: (start: Int, end: Int) -> Unit,
): Scan {
    var i = from
    while (i < to) {
        while (i < to && isListSpace(buffer[i].toInt())) i++
        val start = i
        var end = i
        while (i < to) {
            val c = buffer[i].toInt() and 0xFF
            if (c == ','.code) break
            if (c == '"'.code) {
                val close = quotedStringEnd(buffer, i, to)
                if (close < 0) return Scan.Malformed
                i = close
                end = i
                continue
            }
            if (!Syntax.isFieldValueOctet(c)) return Scan.Malformed
            i++
            if (c != Syntax.SP && c != Syntax.HTAB) end = i
        }
        if (end > start) element(start, end)
        i++
    }
    return Scan.Complete
}

@PublishedApi
internal fun isListSpace(c: Int): Boolean = c == Syntax.SP || c == Syntax.HTAB

/**
 * The index just past the quoted-string that opens at [open] (a `"`), or -1 when it does not close before [to] or holds
 * an octet `qdtext` and `quoted-pair` do not allow (RFC 9110 §5.6.4).
 */
@InternalHttpApi
@ExperimentalHttpApi
public fun quotedStringEnd(
    buffer: ReadBuffer,
    open: Int,
    to: Int,
): Int {
    var i = open + 1
    while (i < to) {
        val c = buffer[i].toInt() and 0xFF
        when {
            c == '"'.code -> return i + 1
            c == '\\'.code -> {
                if (i + 1 >= to) return -1
                val escaped = buffer[i + 1].toInt() and 0xFF
                if (!Syntax.isFieldValueOctet(escaped)) return -1
                i += 2
            }
            Syntax.isQdtext(c) -> i++
            else -> return -1
        }
    }
    return -1
}

/**
 * The text of the quoted-string at `[open, end)` of [buffer] (as [quotedStringEnd] found it) without its quotes and
 * with each quoted-pair undone, one char per octet.
 */
@InternalHttpApi
@ExperimentalHttpApi
public fun unquote(
    buffer: ReadBuffer,
    open: Int,
    end: Int,
): String {
    val text = StringBuilder(end - open)
    var i = open + 1
    while (i < end - 1) {
        var c = buffer[i].toInt() and 0xFF
        if (c == '\\'.code) c = buffer[++i].toInt() and 0xFF
        text.append(c.toChar())
        i++
    }
    return text.toString()
}
