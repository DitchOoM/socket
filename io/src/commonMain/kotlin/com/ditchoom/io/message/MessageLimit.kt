package com.ditchoom.io.message

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Value

/**
 * The largest message of one direction: what an endpoint advertises (RFC 8841 section 6 `a=max-message-size`, a WebSocket
 * option) and enforces on what the peer sends. One value for both, so a promise and its enforcement cannot drift apart.
 *
 * Sealed rather than a number because the wire spells "no limit" as `0` (RFC 8841 section 6): the largest answer written with
 * the smallest number, which a comparison reads backwards. [Unbounded] names it, and [Bytes] cannot hold zero, so the
 * inverted value does not exist.
 */
@ExperimentalIoApi
sealed interface MessageLimit {
    /** Whether a message of [size] bytes is within this limit. The empty message always is. */
    fun admits(size: Long): Boolean

    /**
     * No ceiling: accept whatever the peer sends, bounded only by memory. Advertised as `0` on the wire. Not the default: a
     * receiver with no ceiling is one whose memory a peer paces.
     */
    data object Unbounded : MessageLimit {
        override fun admits(size: Long): Boolean = true
    }

    /** A ceiling of at least one byte; a zero ceiling, which would accept nothing but the empty message, is not constructible. */
    @Value
    class Bytes private constructor(
        val size: ByteCount,
    ) : MessageLimit {
        override fun admits(size: Long): Boolean = size <= this.size.inWholeBytes

        @ExperimentalIoApi
        companion object {
            internal fun ofPositive(size: ByteCount): Bytes = Bytes(size)
        }
    }

    /** What [of] made: a [Bytes] limit, or the refusal of a size that is not one. */
    sealed interface Made {
        /** [limit] is the limit asked for. */
        @Value
        class Limit(
            val limit: Bytes,
        ) : Made

        /** The size was zero or negative: a limit of nothing is [Unbounded] on the wire and a mistake anywhere else. */
        data object NotPositive : Made
    }

    @ExperimentalIoApi
    companion object {
        /** 256 KiB, the JSEP and browser default: what an unconfigured session advertises (not the 64 KiB assumed of a peer that said nothing). */
        val Default: Bytes = Bytes.ofPositive(262_144L.bytes)

        /** A limit of [size], or [Made.NotPositive]. */
        fun of(size: ByteCount): Made = if (size.inWholeBytes >= 1L) Made.Limit(Bytes.ofPositive(size)) else Made.NotPositive
    }
}
