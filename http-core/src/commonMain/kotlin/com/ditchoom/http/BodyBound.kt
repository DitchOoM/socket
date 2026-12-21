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

    /** Whether the declaration is an exact count above zero: content must follow. */
    public val declaresContent: Boolean get() = raw > 0

    /** [exactly] with the count when the declaration is one, else [none] or [invalid]: the three shapes, with no stand-in value for a count that is not there. */
    public inline fun <R> fold(
        none: () -> R,
        exactly: (count: Long) -> R,
        invalid: () -> R,
    ): R =
        when {
            isExact -> exactly(rawBits)
            isInvalid -> invalid()
            else -> none()
        }

    @PublishedApi
    internal val rawBits: Long get() = raw

    /**
     * The mismatch of [offered] bytes of content with this declaration: [ContentLengthMismatch.Passed] or [ContentLengthMismatch.Short]
     * for a count, [ContentLengthMismatch.Unreadable] for a declaration that cannot be held. Ask only after [fitAfter] or [fitAtEnd]
     * said the content does not fit, which a message that declared nothing never does.
     */
    public fun mismatch(offered: Long): ContentLengthMismatch =
        when {
            raw >= 0 -> ContentLengthMismatch.of(raw, offered)
            raw == INVALID_RAW -> ContentLengthMismatch.Unreadable()
            else -> error("no content-length was declared, so no content can mismatch it")
        }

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
