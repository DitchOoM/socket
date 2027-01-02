// Third-party notice: THIRD_PARTY_NOTICES/ietf-rfc.md
// Copied by hand from the IETF RFC code components named here: RFC 7541 (HPACK) Appendix B, the Huffman code table (compiled into the published artifact).
// Code components of an RFC are under the Revised BSD licence (IETF Trust Legal Provisions s.4); the RFC text around them is not copied.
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

    private val CODES_AND_LENGTHS = LongArray(256) { (CODES[it].toLong() shl 5) or LENGTHS[it].toLong() }

    // Decode table: for each of the 256 internal nodes of the code's tree and each octet, one Int: bits 0-7 the node
    // reached, bits 8-9 how many symbols the octet completed (bits 16-23 the first, 24-31 the second), bit 10 the walk hit
    // EOS. A completed symbol restarts the walk at the root; with codes of 5 bits or more one octet completes at most two.
    // One lookup per octet: 1.4x (x86) to 1.7x (Apple M) as fast as a nibble table on the hpack-test-case strings, for
    // 256 KiB of table instead of 16.
    private val STEPS: IntArray

    // Whether ending the string at a node is valid padding: the node lies on the all-ones path, at most 7 bits deep.
    private val ACCEPTS: IntArray

    /** [decode]'s answer for an invalid string. */
    public const val INVALID: Int = -1

    /** [decode]'s answer when its output filled. */
    public const val NO_ROOM: Int = -2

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
        STEPS = IntArray(next * 256)
        for (state in 0 until next) {
            for (octet in 0 until 256) {
                var node = state
                var entry = 0
                var count = 0
                for (b in 7 downTo 0) {
                    val c = if ((octet ushr b) and 1 == 1) child1[node] else child0[node]
                    if (c < 0) {
                        val sym = -c - 1
                        if (sym == EOS) {
                            entry = FAILS
                            count = 0
                            node = 0
                            break
                        }
                        entry = entry or (sym shl (16 + 8 * count))
                        count++
                        node = 0
                    } else {
                        node = c
                    }
                }
                STEPS[state * 256 + octet] = entry or (count shl 8) or node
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
            val step = STEPS[(state shl 8) or (source[i].toInt() and 0xFF)]
            val count = (step ushr 8) and 0x7
            if (count != 0) {
                if (count and (FAILS ushr 8) != 0) return INVALID
                if (limit - p < count) return NO_ROOM
                out[p++] = (step ushr 16).toByte()
                if (count == 2) out[p++] = (step ushr 24).toByte()
            }
            state = step and 0xFF
        }
        out.position(p)
        val written = p - start
        return if (ACCEPTS[state] == 1) written else INVALID
    }

    /** How many bits the code of [octet] has. */
    internal fun bits(octet: Int): Int = LENGTHS[octet]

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

    /** How many bits [octet]'s code is. */
    public fun bitsOf(octet: Int): Int = LENGTHS[octet]

    /** [octet]'s code and, in the low 5 bits, how many bits it is: for text whose octets are made as they are encoded. */
    public fun codeOf(octet: Int): Long = CODES_AND_LENGTHS[octet]

    /** Writes the last [bits] (fewer than 8) bits of [acc] to [out], padded with ones; nothing when there are none. */
    public fun pad(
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
 * The prefixed integer of HPACK and QPACK (RFC 7541 §5.1): a value in the low `prefix` bits of a first octet, continued
 * in 7-bit groups when it does not fit. One codec for both: each protocol sets its own largest value and says what
 * too large and too short mean. Allocation-free.
 */
@InternalHttpApi
@ExperimentalHttpApi
public object PrefixedInteger {
    /** The largest value [read] accepts: 2^31 − 1, more than any length or index HTTP/2 can carry. */
    public const val MAX: Long = Int.MAX_VALUE.toLong()

    /** The largest value HTTP/3 accepts: 2^62 − 1, the largest QUIC variable-length integer. */
    public const val MAX_WIDE: Long = (1L shl 62) - 1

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
        return scan(
            first = source[at].toInt() and 0xFF,
            prefix = prefix,
            max = MAX,
            octetAt = { i -> if (at + i < limit) source[at + i].toInt() and 0xFF else -1 },
            done = { value, octets -> value or (octets.toLong() shl 32) },
            needMore = { NEED_MORE },
            tooLarge = { TOO_LARGE },
        )
    }

    /**
     * Decodes the integer of [first], the octet that holds the prefix, and of the octets after it: `octetAt(i)` is the octet
     * `i` after the first (from 1), or -1 when there is none yet. Ends in [done] with the value (at most [max]) and the octets it
     * took, counting the first; in [needMore] when the octets run out; in [tooLarge], given the index of the octet that passes it, when the value would pass [max].
     */
    public inline fun <R> scan(
        first: Int,
        prefix: Int,
        max: Long,
        octetAt: (Int) -> Int,
        done: (value: Long, octets: Int) -> R,
        needMore: () -> R,
        tooLarge: (at: Int) -> R,
    ): R {
        val full = (1 shl prefix) - 1
        var value = (first and full).toLong()
        if (value < full) return done(value, 1)
        val lastShift = ((63 - max.countLeadingZeroBits()) / 7) * 7
        var shift = 0
        var i = 1
        while (true) {
            val b = octetAt(i)
            if (b < 0) return needMore()
            val addend = (b and 0x7F).toLong() shl shift
            if (shift > lastShift || value > max - addend) return tooLarge(i)
            value += addend
            i++
            if (b and 0x80 == 0) return done(value, i)
            shift += 7
        }
    }

    /** The value of a [read] answer. */
    public fun value(read: Long): Int = (read and 0xFFFFFFFFL).toInt()

    /** The octets a [read] answer took. */
    public fun octets(read: Long): Int = (read ushr 32).toInt()

    /** The octets [write] takes for [value] in a [prefix]-bit prefix. */
    public fun size(
        value: Int,
        prefix: Int,
    ): Int = size(value.toLong(), prefix)

    /** The octets [write] takes for [value] in a [prefix]-bit prefix. */
    public fun size(
        value: Long,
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
        write(value.toLong(), prefix, flags, out)
    }

    /** Writes [value] in a [prefix]-bit prefix, with [flags] in the first octet's high bits. */
    public fun write(
        value: Long,
        prefix: Int,
        flags: Int,
        out: WriteBuffer,
    ) {
        val max = (1 shl prefix) - 1
        if (value < max) {
            out.writeByte((flags or value.toInt()).toByte())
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
