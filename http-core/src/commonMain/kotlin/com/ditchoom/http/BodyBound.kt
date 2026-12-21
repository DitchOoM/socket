package com.ditchoom.http

import com.ditchoom.buffer.ReadBuffer
import kotlin.jvm.JvmInline

/** Whether the content received so far fits what the message declared. */
@InternalHttpApi
public enum class BodyFit {
    /** Within the declared length (or nothing was declared). */
    Fits,

    /** Past the declared length: more content than `content-length` said. */
    Exceeds,

    /** The message ended before its declared length: less content than `content-length` said. */
    Short,
}

/**
 * What a message's `content-length` holds its content to: nothing, an exact byte count, or a declaration that cannot be
 * held (RFC 9110 §8.6, RFC 9113 §8.1.1, RFC 9114 §4.1.2). The same rule for the HTTP/2 and HTTP/3 receive paths and the
 * HTTP/2 send path: [fitAfter] each piece, [fitAtEnd] the end. One `Long` and no object, so a slot that holds one stays
 * allocation-free.
 */
@InternalHttpApi
@JvmInline
public value class BodyBound private constructor(
    private val raw: Long,
) {
    /** Whether the declaration is a count the content can be held to. */
    public val isExact: Boolean get() = raw >= 0

    /** Whether the declaration is unusable: a value that is not a count, or values that disagree. */
    public val isInvalid: Boolean get() = raw == INVALID_RAW

    /** The count the content must come to, or -1 when [isExact] is false. */
    public val count: Long get() = if (raw >= 0) raw else -1

    /**
     * This bound after one more `content-length` value, the octets of [buffer] at `[from, to)`: the value must read as a
     * count ([ContentLength.read], so a list of equal counts is that count) and agree with any earlier one. Invalid
     * stays invalid.
     */
    public fun declare(
        buffer: ReadBuffer,
        from: Int,
        to: Int,
    ): BodyBound {
        if (raw == INVALID_RAW) return this
        return ContentLength.read(buffer, from, to).fold(
            valid = { one -> if (raw == NONE_RAW || raw == one) BodyBound(one) else Invalid },
            invalid = { Invalid },
        )
    }

    /** [fitAtEnd]'s counterpart for a piece: [received] is the total including that piece. */
    public fun fitAfter(received: Long): BodyFit = if (raw >= 0 && received > raw) BodyFit.Exceeds else BodyFit.Fits

    /** The message ended with [received] bytes of content. */
    public fun fitAtEnd(received: Long): BodyFit =
        when {
            raw < 0 -> BodyFit.Fits
            received > raw -> BodyFit.Exceeds
            received < raw -> BodyFit.Short
            else -> BodyFit.Fits
        }

    override fun toString(): String =
        when (raw) {
            NONE_RAW -> "BodyBound.None"
            INVALID_RAW -> "BodyBound.Invalid"
            else -> "BodyBound.Exactly($raw)"
        }

    public companion object {
        private const val NONE_RAW = -1L
        private const val INVALID_RAW = -2L

        /** No length declared: nothing to hold the content to. */
        public val None: BodyBound = BodyBound(NONE_RAW)

        /** A declaration that cannot be held. */
        public val Invalid: BodyBound = BodyBound(INVALID_RAW)

        /** Exactly [bytes] of content (not negative). */
        public fun exactly(bytes: Long): BodyBound = if (bytes >= 0) BodyBound(bytes) else Invalid
    }
}
