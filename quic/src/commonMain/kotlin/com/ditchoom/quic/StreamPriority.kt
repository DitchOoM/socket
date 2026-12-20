package com.ditchoom.quic

import com.ditchoom.outcome.Value
import kotlin.jvm.JvmInline

/**
 * How urgently a stream's bytes leave (RFC 9218 section 4.1): `0` first, `7` last. Streams of a lower urgency are sent
 * before any stream of a higher one that has bytes ready. Made with [of], which answers [Made.OutOfRange] for a number the
 * RFC does not define; there is no value outside `0..7`.
 */
@JvmInline
value class Urgency private constructor(
    /** The number on the wire, `0..7`. */
    val level: Int,
) {
    /** What [of] made: the urgency, or the refusal of a number that is none. */
    sealed interface Made {
        /** [urgency] is the urgency asked for. */
        @Value
        class Ok(
            val urgency: Urgency,
        ) : Made

        /** The number was below `0` or above `7`. */
        data object OutOfRange : Made
    }

    companion object {
        /** `0`: sent before everything else. */
        val Highest: Urgency = Urgency(0)

        /** `3`, the RFC default of a stream that states none. */
        val Default: Urgency = Urgency(3)

        /** `7`: sent only when nothing more urgent has bytes ready. */
        val Lowest: Urgency = Urgency(7)

        /** The urgency [level], or [Made.OutOfRange]. */
        fun of(level: Int): Made = if (level in 0..7) Made.Ok(Urgency(level)) else Made.OutOfRange
    }
}

/**
 * How the streams of one urgency share the connection (RFC 9218 section 4.2): the second half of a [StreamPriority].
 * A [Boolean] on the wire (`i`), a pair of names here, so a call site says which it means.
 */
sealed interface Interleaving {
    /**
     * The stream's bytes may be interleaved with those of the other incremental streams of its urgency: each gets turns, so
     * all of them make progress together. For a response a receiver can use as it arrives, such as an image that renders in passes.
     */
    data object Incremental : Interleaving

    /**
     * The stream is sent whole before the next stream of its urgency gets bytes out, in the order the streams were created.
     * For a response only usable complete, such as a script or a stylesheet.
     */
    data object WholeFirst : Interleaving
}

/**
 * The priority of one stream (RFC 9218): its [urgency] and whether its urgency level shares the connection by
 * [Interleaving]. The RFC's default is [Default], urgency 3 and [Interleaving.WholeFirst]. Change one half with
 * [withUrgency] or [withInterleaving]; the constructor is private so a half added later is not a break.
 *
 * Applied with [QuicSendStream.reprioritize], or when opening with [QuicConnection.open]'s priority form. What the peer's
 * packets carry is not changed: only the order in which this endpoint sends what it has ready.
 */
@Value
class StreamPriority private constructor(
    val urgency: Urgency,
    val interleaving: Interleaving,
) {
    /** This priority with [urgency]. */
    fun withUrgency(urgency: Urgency): StreamPriority = StreamPriority(urgency, interleaving)

    /** This priority with [interleaving]. */
    fun withInterleaving(interleaving: Interleaving): StreamPriority = StreamPriority(urgency, interleaving)

    companion object {
        /** RFC 9218 section 4: urgency 3, [Interleaving.WholeFirst]. */
        val Default: StreamPriority = StreamPriority(Urgency.Default, Interleaving.WholeFirst)
    }
}
