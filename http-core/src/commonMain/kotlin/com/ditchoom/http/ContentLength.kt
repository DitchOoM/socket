package com.ditchoom.http

import com.ditchoom.buffer.ReadBuffer
import kotlin.jvm.JvmInline

/**
 * A Content-Length field value read (RFC 9110 §8.6, RFC 9112 §6.3 rule 5): a decimal count of octets, or invalid. A
 * comma-separated list of equal valid counts (`42, 42`, what a proxy that merged duplicate lines sends) reads as that
 * count; any other list, a sign, whitespace inside, or a count past [Long.MAX_VALUE] is invalid.
 */
@InternalHttpApi
@ExperimentalHttpApi
@JvmInline
public value class ContentLength private constructor(
    private val raw: Long,
) {
    public inline fun <R> fold(
        valid: (bytes: Long) -> R,
        invalid: () -> R,
    ): R = if (rawValue() >= 0) valid(rawValue()) else invalid()

    @PublishedApi
    internal fun rawValue(): Long = raw

    override fun toString(): String = if (raw >= 0) "ContentLength($raw)" else "ContentLength.Invalid"

    public companion object {
        private val Invalid = ContentLength(-1)

        /** Reads the value in [buffer] at `[from, to)`; the position is not moved; allocates nothing. */
        public fun read(
            buffer: ReadBuffer,
            from: Int,
            to: Int,
        ): ContentLength {
            var count = -1L
            val scan =
                forEachListElement(buffer, from, to) { start, end ->
                    val one = decimal(buffer, start, end)
                    count =
                        when {
                            one < 0 -> -2
                            count == -1L -> one
                            count != one -> -2
                            else -> count
                        }
                }
            return if (scan == Scan.Complete && count >= 0) ContentLength(count) else Invalid
        }

        /** The count of `1*DIGIT` at `[from, to)`, or -1. */
        private fun decimal(
            buffer: ReadBuffer,
            from: Int,
            to: Int,
        ): Long {
            if (from >= to) return -1
            var value = 0L
            for (i in from until to) {
                val digit = (buffer[i].toInt() and 0xFF) - '0'.code
                if (digit !in 0..9) return -1
                if (value > (Long.MAX_VALUE - digit) / 10) return -1
                value = value * 10 + digit
            }
            return value
        }
    }
}
