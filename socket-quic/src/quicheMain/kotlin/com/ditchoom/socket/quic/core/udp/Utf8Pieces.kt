package com.ditchoom.socket.quic.core.udp

import com.ditchoom.socket.quic.core.observe.CallerSide

/** [text]'s chars from `from` until `to`, as one sequence a platform writes without a copy; one per writer, re-aimed. */
@CallerSide
internal class TextWindow : CharSequence {
    private var text: CharSequence = ""
    private var from = 0
    private var to = 0

    fun over(
        text: CharSequence,
        from: Int,
        to: Int,
    ): TextWindow {
        this.text = text
        this.from = from
        this.to = to
        return this
    }

    override val length: Int get() = to - from

    override fun get(index: Int): Char = text[from + index]

    override fun subSequence(
        startIndex: Int,
        endIndex: Int,
    ): CharSequence = text.subSequence(from + startIndex, from + endIndex)

    override fun toString(): String = text.subSequence(from, to).toString()
}

/** The most UTF-8 bytes one UTF-16 char takes. */
internal const val UTF8_MOST_PER_CHAR = 3

/** Whether the char at [index] pairs with the next into one supplementary character. */
internal fun pairsAt(
    text: CharSequence,
    index: Int,
): Boolean = text[index].isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()

/** Whether the char at [index] is a surrogate without its pair. */
internal fun loneAt(
    text: CharSequence,
    index: Int,
): Boolean = text[index].isSurrogate() && !pairsAt(text, index)

/** The UTF-8 bytes of the sequence at [index], a lone surrogate counted as three. */
internal fun utf8LengthAt(
    text: CharSequence,
    index: Int,
): Int {
    val c = text[index].code
    return when {
        c < 0x80 -> 1
        c < 0x800 -> 2
        pairsAt(text, index) -> 4
        else -> 3
    }
}

/** The index after the longest run of [text] from [from] whose UTF-8 fits [room] bytes, a lone surrogate counted as three. */
internal fun utf8Fitting(
    text: CharSequence,
    from: Int,
    room: Int,
): Int {
    var bytes = 0
    var i = from
    while (i < text.length) {
        val length = utf8LengthAt(text, i)
        if (bytes + length > room) return i
        bytes += length
        i += if (length == 4) 2 else 1
    }
    return i
}

/** The UTF-8 bytes of the well-formed sequence at [index], first byte in the high bits, [utf8LengthAt] of them. */
internal fun utf8BytesAt(
    text: CharSequence,
    index: Int,
): Long {
    val c = text[index].code
    return when {
        c < 0x80 -> c.toLong()
        c < 0x800 -> (0xC0 or (c ushr 6)).toLong() shl 8 or tail(c)
        !pairsAt(text, index) -> (0xE0 or (c ushr 12)).toLong() shl 16 or (tail(c ushr 6) shl 8) or tail(c)
        else -> {
            val point = 0x10000 + ((c - 0xD800) shl 10) + (text[index + 1].code - 0xDC00)
            (0xF0 or (point ushr 18)).toLong() shl 24 or (tail(point ushr 12) shl 16) or (tail(point ushr 6) shl 8) or tail(point)
        }
    }
}

/** A UTF-8 continuation byte carrying the low six bits of [bits]. */
private fun tail(bits: Int): Long = (0x80 or (bits and 0x3F)).toLong()
