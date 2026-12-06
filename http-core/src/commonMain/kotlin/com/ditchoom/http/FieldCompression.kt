package com.ditchoom.http

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer

/**
 * The Huffman code HPACK defines (RFC 7541 §5.2, Appendix B) and QPACK reuses unchanged (RFC 9204 §4.1.2): a canonical
 * code over the 256 octets plus EOS, the 30-bit all-ones symbol used only as padding. Allocation-free both ways: decode
 * walks a table of 4-bit steps built once, encode writes bits straight to the buffer.
 */
@InternalHttpApi
@ExperimentalHttpApi
public object Huffman {
    private const val EOS = 256

    /** The code of each symbol, right-aligned; index = octet, 256 = EOS. */
    private val CODES =
        intArrayOf(
            0x1ff8,
            0x7fffd8,
            0xfffffe2,
            0xfffffe3,
            0xfffffe4,
            0xfffffe5,
            0xfffffe6,
            0xfffffe7,
            0xfffffe8,
            0xffffea,
            0x3ffffffc,
            0xfffffe9,
            0xfffffea,
            0x3ffffffd,
            0xfffffeb,
            0xfffffec,
            0xfffffed,
            0xfffffee,
            0xfffffef,
            0xffffff0,
            0xffffff1,
            0xffffff2,
            0x3ffffffe,
            0xffffff3,
            0xffffff4,
            0xffffff5,
            0xffffff6,
            0xffffff7,
            0xffffff8,
            0xffffff9,
            0xffffffa,
            0xffffffb,
            0x14,
            0x3f8,
            0x3f9,
            0xffa,
            0x1ff9,
            0x15,
            0xf8,
            0x7fa,
            0x3fa,
            0x3fb,
            0xf9,
            0x7fb,
            0xfa,
            0x16,
            0x17,
            0x18,
            0x0,
            0x1,
            0x2,
            0x19,
            0x1a,
            0x1b,
            0x1c,
            0x1d,
            0x1e,
            0x1f,
            0x5c,
            0xfb,
            0x7ffc,
            0x20,
            0xffb,
            0x3fc,
            0x1ffa,
            0x21,
            0x5d,
            0x5e,
            0x5f,
            0x60,
            0x61,
            0x62,
            0x63,
            0x64,
            0x65,
            0x66,
            0x67,
            0x68,
            0x69,
            0x6a,
            0x6b,
            0x6c,
            0x6d,
            0x6e,
            0x6f,
            0x70,
            0x71,
            0x72,
            0xfc,
            0x73,
            0xfd,
            0x1ffb,
            0x7fff0,
            0x1ffc,
            0x3ffc,
            0x22,
            0x7ffd,
            0x3,
            0x23,
            0x4,
            0x24,
            0x5,
            0x25,
            0x26,
            0x27,
            0x6,
            0x74,
            0x75,
            0x28,
            0x29,
            0x2a,
            0x7,
            0x2b,
            0x76,
            0x2c,
            0x8,
            0x9,
            0x2d,
            0x77,
            0x78,
            0x79,
            0x7a,
            0x7b,
            0x7ffe,
            0x7fc,
            0x3ffd,
            0x1ffd,
            0xffffffc,
            0xfffe6,
            0x3fffd2,
            0xfffe7,
            0xfffe8,
            0x3fffd3,
            0x3fffd4,
            0x3fffd5,
            0x7fffd9,
            0x3fffd6,
            0x7fffda,
            0x7fffdb,
            0x7fffdc,
            0x7fffdd,
            0x7fffde,
            0xffffeb,
            0x7fffdf,
            0xffffec,
            0xffffed,
            0x3fffd7,
            0x7fffe0,
            0xffffee,
            0x7fffe1,
            0x7fffe2,
            0x7fffe3,
            0x7fffe4,
            0x1fffdc,
            0x3fffd8,
            0x7fffe5,
            0x3fffd9,
            0x7fffe6,
            0x7fffe7,
            0xffffef,
            0x3fffda,
            0x1fffdd,
            0xfffe9,
            0x3fffdb,
            0x3fffdc,
            0x7fffe8,
            0x7fffe9,
            0x1fffde,
            0x7fffea,
            0x3fffdd,
            0x3fffde,
            0xfffff0,
            0x1fffdf,
            0x3fffdf,
            0x7fffeb,
            0x7fffec,
            0x1fffe0,
            0x1fffe1,
            0x3fffe0,
            0x1fffe2,
            0x7fffed,
            0x3fffe1,
            0x7fffee,
            0x7fffef,
            0xfffea,
            0x3fffe2,
            0x3fffe3,
            0x3fffe4,
            0x7ffff0,
            0x3fffe5,
            0x3fffe6,
            0x7ffff1,
            0x3ffffe0,
            0x3ffffe1,
            0xfffeb,
            0x7fff1,
            0x3fffe7,
            0x7ffff2,
            0x3fffe8,
            0x1ffffec,
            0x3ffffe2,
            0x3ffffe3,
            0x3ffffe4,
            0x7ffffde,
            0x7ffffdf,
            0x3ffffe5,
            0xfffff1,
            0x1ffffed,
            0x7fff2,
            0x1fffe3,
            0x3ffffe6,
            0x7ffffe0,
            0x7ffffe1,
            0x3ffffe7,
            0x7ffffe2,
            0xfffff2,
            0x1fffe4,
            0x1fffe5,
            0x3ffffe8,
            0x3ffffe9,
            0xffffffd,
            0x7ffffe3,
            0x7ffffe4,
            0x7ffffe5,
            0xfffec,
            0xfffff3,
            0xfffed,
            0x1fffe6,
            0x3fffe9,
            0x1fffe7,
            0x1fffe8,
            0x7ffff3,
            0x3fffea,
            0x3fffeb,
            0x1ffffee,
            0x1ffffef,
            0xfffff4,
            0xfffff5,
            0x3ffffea,
            0x7ffff4,
            0x3ffffeb,
            0x7ffffe6,
            0x3ffffec,
            0x3ffffed,
            0x7ffffe7,
            0x7ffffe8,
            0x7ffffe9,
            0x7ffffea,
            0x7ffffeb,
            0xffffffe,
            0x7ffffec,
            0x7ffffed,
            0x7ffffee,
            0x7ffffef,
            0x7fffff0,
            0x3ffffee,
            0x3fffffff,
        )

    /** The bit length of each symbol's code. */
    private val LENGTHS =
        intArrayOf(
            13,
            23,
            28,
            28,
            28,
            28,
            28,
            28,
            28,
            24,
            30,
            28,
            28,
            30,
            28,
            28,
            28,
            28,
            28,
            28,
            28,
            28,
            30,
            28,
            28,
            28,
            28,
            28,
            28,
            28,
            28,
            28,
            6,
            10,
            10,
            12,
            13,
            6,
            8,
            11,
            10,
            10,
            8,
            11,
            8,
            6,
            6,
            6,
            5,
            5,
            5,
            6,
            6,
            6,
            6,
            6,
            6,
            6,
            7,
            8,
            15,
            6,
            12,
            10,
            13,
            6,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            7,
            8,
            7,
            8,
            13,
            19,
            13,
            14,
            6,
            15,
            5,
            6,
            5,
            6,
            5,
            6,
            6,
            6,
            5,
            7,
            7,
            6,
            6,
            6,
            5,
            6,
            7,
            6,
            5,
            5,
            6,
            7,
            7,
            7,
            7,
            7,
            15,
            11,
            14,
            13,
            28,
            20,
            22,
            20,
            20,
            22,
            22,
            22,
            23,
            22,
            23,
            23,
            23,
            23,
            23,
            24,
            23,
            24,
            24,
            22,
            23,
            24,
            23,
            23,
            23,
            23,
            21,
            22,
            23,
            22,
            23,
            23,
            24,
            22,
            21,
            20,
            22,
            22,
            23,
            23,
            21,
            23,
            22,
            22,
            24,
            21,
            22,
            23,
            23,
            21,
            21,
            22,
            21,
            23,
            22,
            23,
            23,
            20,
            22,
            22,
            22,
            23,
            22,
            22,
            23,
            26,
            26,
            20,
            19,
            22,
            23,
            22,
            25,
            26,
            26,
            26,
            27,
            27,
            26,
            24,
            25,
            19,
            21,
            26,
            27,
            27,
            26,
            27,
            24,
            21,
            21,
            26,
            26,
            28,
            27,
            27,
            27,
            20,
            24,
            20,
            21,
            22,
            21,
            21,
            23,
            22,
            22,
            25,
            25,
            24,
            24,
            26,
            23,
            26,
            27,
            26,
            26,
            27,
            27,
            27,
            27,
            27,
            28,
            27,
            27,
            27,
            27,
            27,
            26,
            30,
        )

    // Decode table: for each of the 256 internal nodes of the code's tree and each 4-bit nibble, one Int:
    // bits 0-8 the node reached, bit 9 a symbol was completed on the way (bits 16-23 hold it), bit 10 the walk hit EOS.
    // A completed symbol restarts the walk at the root; with codes of 5 bits or more one nibble completes at most one.
    private val STEPS: IntArray

    // Whether ending the string at a node is valid padding: the node lies on the all-ones path, at most 7 bits deep.
    private val ACCEPTS: IntArray

    /** [decode]'s answer for an invalid string. */
    public const val INVALID: Int = -1

    /** [decode]'s answer when its output filled. */
    public const val NO_ROOM: Int = -2

    private const val EMITS = 1 shl 9
    private const val FAILS = 1 shl 10

    init {
        val child0 = IntArray(512)
        val child1 = IntArray(512)
        var next = 1
        for (sym in 0..EOS) {
            val code = CODES[sym]
            var node = 0
            for (i in LENGTHS[sym] - 1 downTo 0) {
                val bit = (code ushr i) and 1
                val children = if (bit == 1) child1 else child0
                if (i == 0) {
                    children[node] = -sym - 1
                } else {
                    if (children[node] == 0) children[node] = next++
                    node = children[node]
                }
            }
        }
        STEPS = IntArray(next * 16)
        for (state in 0 until next) {
            for (nibble in 0 until 16) {
                var node = state
                var entry = 0
                for (b in 3 downTo 0) {
                    val bit = (nibble ushr b) and 1
                    val c = if (bit == 1) child1[node] else child0[node]
                    if (c < 0) {
                        val sym = -c - 1
                        if (sym == EOS) {
                            entry = entry or FAILS
                            node = 0
                            break
                        }
                        entry = entry or EMITS or (sym shl 16)
                        node = 0
                    } else {
                        node = c
                    }
                }
                STEPS[state * 16 + nibble] = entry or node
            }
        }
        ACCEPTS = IntArray(next)
        var node = 0
        ACCEPTS[0] = 1
        for (depth in 1..7) {
            node = child1[node]
            if (node <= 0) break
            ACCEPTS[node] = 1
        }
    }

    /**
     * Decodes the Huffman string at `[from, to)` of [source] (read by index; its position is not moved) and writes its
     * octets to [out]. Answers the octets written; [INVALID] when the string holds EOS, its padding is longer than 7 bits,
     * or the padding is not all ones (RFC 7541 §5.2); [NO_ROOM] when [out] filled first ([out]'s position is then not moved).
     */
    public fun decode(
        source: ReadBuffer,
        from: Int,
        to: Int,
        out: WriteBuffer,
    ): Int {
        var state = 0
        var p = out.position()
        val start = p
        val limit = out.limit()
        for (i in from until to) {
            val octet = source[i].toInt() and 0xFF
            var step = STEPS[(state shl 4) or (octet ushr 4)]
            if (step and (FAILS or EMITS) != 0) {
                if (step and FAILS != 0) return INVALID
                if (p == limit) return NO_ROOM
                out[p++] = (step ushr 16).toByte()
            }
            state = step and 0x1FF
            step = STEPS[(state shl 4) or (octet and 0xF)]
            if (step and (FAILS or EMITS) != 0) {
                if (step and FAILS != 0) return INVALID
                if (p == limit) return NO_ROOM
                out[p++] = (step ushr 16).toByte()
            }
            state = step and 0x1FF
        }
        out.position(p)
        val written = p - start
        return if (ACCEPTS[state] == 1) written else INVALID
    }

    /** The octets [encode] writes for the octets of [source] at `[from, to)`, read by index. */
    public fun encodedLength(
        source: ReadBuffer,
        from: Int,
        to: Int,
    ): Int {
        var bits = 0L
        for (i in from until to) bits += LENGTHS[source[i].toInt() and 0xFF]
        return ((bits + 7) ushr 3).toInt()
    }

    /** The octets [encode] writes for [text], one octet per char (its low 8 bits). */
    public fun encodedLength(text: CharSequence): Int {
        var bits = 0L
        for (c in text) bits += LENGTHS[c.code and 0xFF]
        return ((bits + 7) ushr 3).toInt()
    }

    /** Writes the code of the octets of [source] at `[from, to)` (read by index) to [out], padded with ones. */
    public fun encode(
        source: ReadBuffer,
        from: Int,
        to: Int,
        out: WriteBuffer,
    ) {
        var acc = 0L
        var bits = 0
        for (i in from until to) {
            val o = source[i].toInt() and 0xFF
            acc = (acc shl LENGTHS[o]) or CODES[o].toLong()
            bits += LENGTHS[o]
            while (bits >= 8) {
                bits -= 8
                out.writeByte((acc ushr bits).toByte())
            }
        }
        pad(acc, bits, out)
    }

    /** Writes the code of [text], one octet per char (its low 8 bits), to [out], padded with ones. */
    public fun encode(
        text: CharSequence,
        out: WriteBuffer,
    ) {
        var acc = 0L
        var bits = 0
        for (c in text) {
            val o = c.code and 0xFF
            acc = (acc shl LENGTHS[o]) or CODES[o].toLong()
            bits += LENGTHS[o]
            while (bits >= 8) {
                bits -= 8
                out.writeByte((acc ushr bits).toByte())
            }
        }
        pad(acc, bits, out)
    }

    private fun pad(
        acc: Long,
        bits: Int,
        out: WriteBuffer,
    ) {
        if (bits == 0) return
        val padBits = 8 - bits
        out.writeByte(((acc shl padBits) or ((1L shl padBits) - 1)).toByte())
    }
}

/**
 * The prefixed integer of HPACK and QPACK (RFC 7541 §5.1): a value in the low [prefix] bits of a first octet, continued
 * in 7-bit groups when it does not fit. Allocation-free.
 */
@InternalHttpApi
@ExperimentalHttpApi
public object PrefixedInteger {
    /** The largest value [read] accepts: 2^31 − 1, more than any length or index HTTP/2 can carry. */
    public const val MAX: Long = Int.MAX_VALUE.toLong()

    /** Answer of [read] for an integer that needs more octets than `[at, limit)` holds. */
    public const val NEED_MORE: Long = -1

    /** Answer of [read] for an integer larger than [MAX]. */
    public const val TOO_LARGE: Long = -2

    /**
     * Reads the integer whose first octet is at [at] of [source], by index. Answers `value or (octets shl 32)`; split it
     * with [value] and [octets]. [NEED_MORE] when `[at, limit)` ends inside it; [TOO_LARGE] above [MAX].
     */
    public fun read(
        source: ReadBuffer,
        at: Int,
        limit: Int,
        prefix: Int,
    ): Long {
        if (at >= limit) return NEED_MORE
        val max = (1 shl prefix) - 1
        var value = (source[at].toInt() and max).toLong()
        if (value < max) return value or (1L shl 32)
        var shift = 0
        var i = at + 1
        while (true) {
            if (i >= limit) return NEED_MORE
            val b = source[i++].toInt() and 0xFF
            if (shift > 28) return TOO_LARGE
            value += (b and 0x7F).toLong() shl shift
            if (value > MAX) return TOO_LARGE
            if (b and 0x80 == 0) break
            shift += 7
        }
        return value or ((i - at).toLong() shl 32)
    }

    /** The value of a [read] answer. */
    public fun value(read: Long): Int = (read and 0xFFFFFFFFL).toInt()

    /** The octets a [read] answer took. */
    public fun octets(read: Long): Int = (read ushr 32).toInt()

    /** The octets [write] takes for [value] in a [prefix]-bit prefix. */
    public fun size(
        value: Int,
        prefix: Int,
    ): Int {
        val max = (1 shl prefix) - 1
        if (value < max) return 1
        var rest = value - max
        var n = 2
        while (rest >= 0x80) {
            rest = rest ushr 7
            n++
        }
        return n
    }

    /** Writes [value] in a [prefix]-bit prefix, with [flags] in the first octet's high bits. */
    public fun write(
        value: Int,
        prefix: Int,
        flags: Int,
        out: WriteBuffer,
    ) {
        val max = (1 shl prefix) - 1
        if (value < max) {
            out.writeByte((flags or value).toByte())
            return
        }
        out.writeByte((flags or max).toByte())
        var rest = value - max
        while (rest >= 0x80) {
            out.writeByte(((rest and 0x7F) or 0x80).toByte())
            rest = rest ushr 7
        }
        out.writeByte(rest.toByte())
    }
}
