package com.ditchoom.http

import com.ditchoom.buffer.ReadBuffer

/**
 * Text that takes the place of a secret value in an HPACK block and changes nothing else there: as many octets, and as many in Huffman
 * code (RFC 7541 §5.2). It shows no more of the value than these two numbers, and one octet that makes the value malformed, if one does.
 */
@InternalHttpApi
@ExperimentalHttpApi
public object HuffmanStandIn {
    /** Printable octets by the length of their code: 5 to 8 bits, the ones nearly every value is made of. */
    private val SHORT = List(4) { i -> (0x21..0x7E).filter { Huffman.bits(it) == 5 + i }.map { it.toChar() } }

    /** For each length of code up to 28 bits, one octet a field value may hold, or 0 when no code of a value's octets is that long. */
    private val ONE_OF =
        IntArray(29) { bits -> ((0x21..0x7E) + (0x80..0xFF)).firstOrNull { Huffman.bits(it) == bits } ?: 0 }

    /**
     * For the octets of [value] at `[from, to)`, which this side sends: HPACK writes the shorter of the two forms, and what stands for the
     * value makes it write the same one, as long. Different [number]s give different texts while there are texts of that length.
     */
    public fun of(
        value: ReadBuffer,
        from: Int,
        to: Int,
        number: Int,
    ): String {
        val n = to - from
        val coded = Huffman.encodedLength(value, from, to)
        // Raw: every octet takes 8 bits in the code too, so the code is no shorter. Coded: at most the bits of [coded] octets.
        val bits = if (coded < n) coded * 8 else n * 8
        return even(n, bits, number)
    }

    /**
     * For the octets of [value] at `[from, to)`, which the peer sent in Huffman code as [coded] octets, though it need not be the shorter
     * form: exactly as many in code.
     */
    public fun received(
        value: ReadBuffer,
        from: Int,
        to: Int,
        coded: Int,
    ): String {
        val odd = malformedAt(value, from, to)
        if (odd < 0) return fill(to - from, coded * 8)
        // The octet that breaks the rules of a value stays where it is: a replay must find the head malformed too.
        val octet = value[odd].toInt() and 0xFF
        val rest = fill(to - from - 1, coded * 8 - Huffman.bits(octet))
        return rest.substring(0, odd - from) + octet.toChar() + rest.substring(odd - from)
    }

    /** As [received], for a value that is not in Huffman code. */
    public fun receivedPlain(
        value: ReadBuffer,
        from: Int,
        to: Int,
    ): String {
        val odd = malformedAt(value, from, to)
        val all = "x".repeat(to - from)
        return if (odd < 0) all else all.replaceRange(odd - from, odd - from + 1, (value[odd].toInt() and 0xFF).toChar().toString())
    }

    /** Where the first octet is for which the value is malformed (RFC 9110 §5.5), or -1. */
    private fun malformedAt(
        value: ReadBuffer,
        from: Int,
        to: Int,
    ): Int {
        for (i in from until to) {
            val c = value[i].toInt() and 0xFF
            val blank = c == 0x20 || c == 0x09
            if ((blank && (i == from || i == to - 1)) || (c < 0x20 && c != 0x09) || c == 0x7F) return i
        }
        return -1
    }

    /** [n] octets whose code takes more than [most] - 8 bits and at most [most]. */
    private fun fill(
        n: Int,
        most: Int,
    ): String {
        if (most <= 8 * n) return even(n, most, 0)
        val text = StringBuilder(n)
        var left = most
        for (after in n - 1 downTo 0) {
            var bits = minOf(left - 5 * after, ONE_OF.size - 1)
            while (ONE_OF[bits] == 0) bits--
            text.append(ONE_OF[bits].toChar())
            left -= bits
        }
        return text.toString()
    }

    /** [n] octets whose code takes exactly [bits], between 5 and 8 each: the [number]th such text of one layout. */
    private fun even(
        n: Int,
        bits: Int,
        number: Int,
    ): String {
        if (n == 0) return ""
        val each = bits / n
        val longer = bits % n
        val text = StringBuilder(n)
        var rest = number
        for (i in 0 until n) {
            val from = SHORT[each - 5 + if (i < longer) 1 else 0]
            text.append(from[rest % from.size])
            rest /= from.size
        }
        return text.toString()
    }
}
