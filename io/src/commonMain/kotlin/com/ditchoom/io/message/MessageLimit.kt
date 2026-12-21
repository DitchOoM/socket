package com.ditchoom.io.message

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Value

/**
 * The largest message of one direction: what an endpoint advertises (RFC 8841 section 6 `a=max-message-size`, a WebSocket
 * option) and enforces on what the peer sends. One value for both, so a promise and its enforcement cannot drift apart.
 *
 * There is no "no limit" value and no zero: a receiver with no ceiling is one whose memory a peer paces (RFC 6455 section 10.4
 * says an implementation SHOULD impose a limit on message size). A message of any size is read piece by piece through
 * [readEach], which holds one piece at a time, and the limit then caps how long one message may run. A wire that spells "no
 * limit" as `0` (RFC 8841 section 6) is read by its codec as the most that codec accepts, a number, never as a value of this type.
 */
@ExperimentalIoApi
@Value
class MessageLimit private constructor(
    val size: ByteCount,
) {
    /** Whether a message of [size] bytes is within this limit. The empty message always is. */
    fun admits(size: Long): Boolean = size <= this.size.inWholeBytes

    /** What [of] made: a [MessageLimit], or the refusal of a size that is not one. */
    sealed interface Made {
        /** [limit] is the limit asked for. */
        @Value
        class Limit(
            val limit: MessageLimit,
        ) : Made

        /** The size was zero or negative: there is no limit of nothing, and no limit of "no ceiling". */
        data object NotPositive : Made
    }

    @ExperimentalIoApi
    companion object {
        /**
         * 256 KiB, the JSEP and browser default: what an unconfigured channel advertises and enforces. It is above Netty's and Jetty's
         * WebSocket default (64 KiB per message) and far under the memory a peer could otherwise pace.
         */
        val Default: MessageLimit = MessageLimit(262_144L.bytes)

        /** A limit of [size], or [Made.NotPositive]. */
        fun of(size: ByteCount): Made = if (size.inWholeBytes >= 1L) Made.Limit(MessageLimit(size)) else Made.NotPositive
    }
}
