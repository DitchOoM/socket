package com.ditchoom.http.h1

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.http.ExperimentalHttpApi
import kotlin.jvm.JvmInline

/**
 * How the body after a head is delimited (RFC 9112 §6.3), decided from the head with the smuggling rules applied. Read
 * it with [fold]; no allocation.
 */
@ExperimentalHttpApi
@JvmInline
public value class Framing private constructor(
    private val raw: Long,
) {
    /**
     * [none]: no body (a request without Content-Length or Transfer-Encoding; a response to HEAD; 1xx but 101, 204, 304).
     * [length]: exactly that many bytes. [chunked]: the chunked coding, then trailers. [untilClose]: a response that ends
     * when the server closes. [switched]: the bytes after the head belong to another protocol (101, or 2xx to CONNECT).
     */
    public inline fun <R> fold(
        none: () -> R,
        length: (bytes: ByteCount) -> R,
        chunked: () -> R,
        untilClose: () -> R,
        switched: () -> R,
    ): R =
        when (val r = rawValue()) {
            NONE -> none()
            CHUNKED -> chunked()
            UNTIL_CLOSE -> untilClose()
            SWITCHED -> switched()
            else -> length(r.bytes)
        }

    @PublishedApi
    internal fun rawValue(): Long = raw

    override fun toString(): String =
        fold(
            { "Framing.None" },
            { "Framing.length(${it.inWholeBytes})" },
            { "Framing.Chunked" },
            { "Framing.UntilClose" },
            { "Framing.Switched" },
        )

    public companion object {
        @PublishedApi internal const val NONE: Long = -1

        @PublishedApi internal const val CHUNKED: Long = -2

        @PublishedApi internal const val UNTIL_CLOSE: Long = -3

        @PublishedApi internal const val SWITCHED: Long = -4

        public val None: Framing = Framing(NONE)
        public val Chunked: Framing = Framing(CHUNKED)
        public val UntilClose: Framing = Framing(UNTIL_CLOSE)
        public val Switched: Framing = Framing(SWITCHED)

        /** Exactly [bytes] of body; zero is allowed (`Content-Length: 0`). */
        public fun length(bytes: ByteCount): Framing {
            if (bytes < ByteCount.ZERO) throw LengthOutOfRange(bytes.inWholeBytes)
            return Framing(bytes.inWholeBytes)
        }
    }
}

/** [Framing.length] was given [bytes], below zero. */
@ExperimentalHttpApi
public class LengthOutOfRange(
    public val bytes: Long,
) : IllegalArgumentException() {
    override fun toString(): String = "LengthOutOfRange($bytes)"
}

/** Whether the connection carries another message after this one (RFC 9112 §9.3). Spec-closed. */
@ExperimentalHttpApi
public enum class Persistence {
    /** It does: HTTP/1.1 without `Connection: close`, or HTTP/1.0 with `Connection: keep-alive`. */
    KeepAlive,

    /** It closes after this message: `Connection: close`, HTTP/1.0 without keep-alive, or a body read until close. */
    Close,
}
