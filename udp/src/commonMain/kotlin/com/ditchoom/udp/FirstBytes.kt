package com.ditchoom.udp

import com.ditchoom.outcome.Value

/**
 * A set of first-byte values, 0 to 255: which datagrams a protocol says are its own (RFC 7983, RFC 9443 §3 tell protocols apart
 * by the first byte of a datagram). Four words of bits, so a membership test is a shift and a mask, and building one costs a
 * handful of longs once, when a claim is made.
 *
 * ```
 * FirstBytes.range(20, 63)                                 // DTLS
 * FirstBytes.range(64, 127) + FirstBytes.range(192, 255)   // QUIC: short header with the fixed bit, long header
 * FirstBytes.matching { (it shr 6) == 2 }                  // RTP/RTCP: version 2 in the top two bits
 * ```
 */
@Value
class FirstBytes private constructor(
    private val word0: Long,
    private val word1: Long,
    private val word2: Long,
    private val word3: Long,
) {
    /** True when no first byte is in the set: a claim over nothing can never be handed a datagram, so [share] refuses it. */
    val isEmpty: Boolean get() = (word0 or word1 or word2 or word3) == 0L

    /** Whether [firstByte] (0 to 255, an unsigned byte read as an `Int`) is in the set. */
    operator fun contains(firstByte: Int): Boolean {
        if (firstByte !in 0..MAX) return false
        return (wordOf(firstByte shr 6) ushr (firstByte and 63)) and 1L != 0L
    }

    /** Every first byte in this set or in [other]. */
    operator fun plus(other: FirstBytes): FirstBytes =
        FirstBytes(word0 or other.word0, word1 or other.word1, word2 or other.word2, word3 or other.word3)

    /** The first bytes in both sets: what two claims would have to agree on. */
    infix fun intersect(other: FirstBytes): FirstBytes =
        FirstBytes(word0 and other.word0, word1 and other.word1, word2 and other.word2, word3 and other.word3)

    /** How many first bytes are in the set. */
    val size: Int get() = word0.countOneBits() + word1.countOneBits() + word2.countOneBits() + word3.countOneBits()

    private fun wordOf(index: Int): Long =
        when (index) {
            0 -> word0
            1 -> word1
            2 -> word2
            else -> word3
        }

    /** The set as runs, `0..3, 16..79`. */
    override fun toString(): String {
        if (isEmpty) return "FirstBytes()"
        val runs = StringBuilder()
        var start = -1
        for (b in 0..MAX + 1) {
            val inSet = b <= MAX && b in this
            if (inSet && start < 0) start = b
            if (!inSet && start >= 0) {
                if (runs.isNotEmpty()) runs.append(", ")
                runs.append(if (start == b - 1) "$start" else "$start..${b - 1}")
                start = -1
            }
        }
        return "FirstBytes($runs)"
    }

    companion object {
        private const val MAX = 255

        /** No first byte. */
        val None: FirstBytes = FirstBytes(0, 0, 0, 0)

        /** The first bytes [first] to [last], both included. Throws [ClaimValueOutOfRange] when [first] or [last] is not within 0 to 255; [first] after [last] is the empty set, as a Kotlin range is. */
        fun range(
            first: Int,
            last: Int,
        ): FirstBytes {
            if (first !in 0..MAX) throw ClaimValueOutOfRange("first byte", first.toLong())
            if (last !in 0..MAX) throw ClaimValueOutOfRange("last byte", last.toLong())
            return matching { it in first..last }
        }

        /** The first bytes `b` in 0 to 255 for which [test] answers true: how a claim is derived from a codec's dispatch function. */
        fun matching(test: (Int) -> Boolean): FirstBytes {
            val words = LongArray(4)
            for (b in 0..MAX) if (test(b)) words[b shr 6] = words[b shr 6] or (1L shl (b and 63))
            return FirstBytes(words[0], words[1], words[2], words[3])
        }
    }
}
