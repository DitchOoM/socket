package com.ditchoom.sansio

import com.ditchoom.outcome.CodeOutOfRange
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.describe
import kotlin.jvm.JvmInline

/**
 * A reading of the session's one monotonic clock, in nanoseconds. A [Clock] reads from zero or later, so a reading is
 * never negative.
 */
@ExperimentalSansIoApi
@JvmInline
public value class Nanos(
    public val raw: Long,
)

/** [code] as [Want] and [Next] carry it: 62 bits, the largest any protocol here puts on the wire. */
private fun payload(code: WireCode): Long {
    if (code.wire !in 0..RawCode.MAX) throw CodeOutOfRange(code.wire)
    return code.wire
}

/** A byte count a [Want] was asked for that is not at least one. */
@ExperimentalSansIoApi
public class ByteCountOutOfRange(
    public val bytes: Int,
) : IllegalArgumentException()

/** What a machine wants from the bytes side after [Machine.onBytes]. */
@ExperimentalSansIoApi
@JvmInline
public value class Want private constructor(
    public val raw: Long,
) {
    /** Branches on the answer; a host reads it here. A thin shim: the encoding is read by non-inline members. */
    public inline fun <R> fold(
        more: () -> R,
        atLeast: (bytes: Int) -> R,
        hold: () -> R,
        stop: (code: EndCode) -> R,
    ): R =
        when (case()) {
            CASE_MORE -> more()
            CASE_AT_LEAST -> atLeast(bytes())
            CASE_HOLD -> hold()
            else -> stop(code())
        }

    /** Which answer this is: one of the `CASE_` constants, frozen ABI. */
    @PublishedApi
    internal fun case(): Int =
        when (raw ushr TAG_SHIFT) {
            TAG_COUNT -> if (raw == 0L) CASE_MORE else CASE_AT_LEAST
            TAG_HOLD -> CASE_HOLD
            else -> CASE_STOP
        }

    @PublishedApi
    internal fun bytes(): Int = (raw and PAYLOAD).toInt()

    @PublishedApi
    internal fun code(): EndCode = if (raw == STOP_NO_CODE) EndCode.None else RawCode(raw and PAYLOAD)

    override fun toString(): String = fold({ "Want.More" }, { "Want.atLeast($it)" }, { "Want.Hold" }, { "Want.stop(${it.describe()})" })

    public companion object {
        @PublishedApi internal const val CASE_MORE: Int = 0

        @PublishedApi internal const val CASE_AT_LEAST: Int = 1

        @PublishedApi internal const val CASE_HOLD: Int = 2

        @PublishedApi internal const val CASE_STOP: Int = 3

        private const val TAG_SHIFT: Int = 62
        private const val TAG_COUNT: Long = 0
        private const val TAG_HOLD: Long = 1
        private const val TAG_STOP: Long = 2
        private const val TAG_STOP_NO_CODE: Long = 3
        private const val STOP_NO_CODE: Long = TAG_STOP_NO_CODE shl TAG_SHIFT
        private const val PAYLOAD: Long = (1L shl TAG_SHIFT) - 1

        /**
         * Offer me whatever arrives next, with what I left unread in front of it; or what I left unread at once, after a
         * flush that answers [Next.Reoffer].
         */
        public val More: Want = Want(0)

        /** Offer me nothing until my next [Machine.onFlush] has run. Only for waits that library code ends. */
        public val Hold: Want = Want(TAG_HOLD shl TAG_SHIFT)

        /**
         * Offer again only once [bytes] are unread (a header, a small frame).
         *
         * @throws ByteCountOutOfRange when [bytes] is less than one.
         */
        public fun atLeast(bytes: Int): Want {
            if (bytes < 1) throw ByteCountOutOfRange(bytes)
            return Want(bytes.toLong())
        }

        /**
         * I will read no more: tell the peer with [code] (STOP_SENDING, RST_STREAM), or without one ([EndCode.None]) where
         * the protocol has none. The number is what travels: a host reads any [WireCode] back as a [RawCode].
         *
         * @throws CodeOutOfRange when the code is outside `0..`[RawCode.MAX].
         */
        public fun stop(code: EndCode): Want =
            when (code) {
                EndCode.None -> Want(STOP_NO_CODE)
                is WireCode -> Want(TAG_STOP shl TAG_SHIFT or payload(code))
            }
    }
}

/** What happens after [Machine.onFlush]. */
@ExperimentalSansIoApi
@JvmInline
public value class Next private constructor(
    public val raw: Long,
) {
    /** Branches on the answer; a host reads it here. A thin shim: the encoding is read by non-inline members. */
    public inline fun <R> fold(
        idle: () -> R,
        wakeAt: (time: Nanos) -> R,
        reoffer: () -> R,
        abort: (code: EndCode) -> R,
    ): R =
        when (kind()) {
            CASE_IDLE -> idle()
            CASE_WAKE -> wakeAt(time())
            CASE_REOFFER -> reoffer()
            else -> abort(code())
        }

    /** As the four-way fold, with [Reoffer] read as [Idle]: what a host built before [Reoffer] existed does. */
    @Deprecated(
        "Reads Next.Reoffer as Next.Idle, which leaves the machine's unread bytes waiting: fold with a reoffer branch.",
        level = DeprecationLevel.WARNING,
    )
    public inline fun <R> fold(
        idle: () -> R,
        wakeAt: (time: Nanos) -> R,
        abort: (code: EndCode) -> R,
    ): R =
        when (case()) {
            CASE_IDLE -> idle()
            CASE_WAKE -> wakeAt(time())
            else -> abort(code())
        }

    /**
     * Which answer this is, for the three-way fold inlined into hosts built before [Reoffer]: [Reoffer] is
     * [CASE_IDLE] there, so such a host waits for bytes as it always did instead of aborting. Frozen ABI.
     */
    @PublishedApi
    internal fun case(): Int =
        when (raw ushr TAG_SHIFT) {
            TAG_IDLE -> CASE_IDLE
            TAG_REOFFER -> if (raw == ABORT_NO_CODE) CASE_ABORT else CASE_IDLE
            TAG_WAKE -> CASE_WAKE
            else -> CASE_ABORT
        }

    /** Which answer this is: one of the `CASE_` constants, frozen ABI. */
    @PublishedApi
    internal fun kind(): Int =
        when (raw ushr TAG_SHIFT) {
            TAG_IDLE -> CASE_IDLE
            TAG_WAKE -> CASE_WAKE
            TAG_REOFFER -> if (raw == ABORT_NO_CODE) CASE_ABORT else CASE_REOFFER
            else -> CASE_ABORT
        }

    @PublishedApi
    internal fun time(): Nanos = Nanos(raw and PAYLOAD)

    @PublishedApi
    internal fun code(): EndCode = if (raw == ABORT_NO_CODE) EndCode.None else RawCode(raw and PAYLOAD)

    override fun toString(): String =
        fold({
            "Next.Idle"
        }, { "Next.wakeAt(${it.raw})" }, { "Next.Reoffer" }, { "Next.abort(${it.describe()})" })

    public companion object {
        @PublishedApi internal const val CASE_IDLE: Int = 0

        @PublishedApi internal const val CASE_WAKE: Int = 1

        @PublishedApi internal const val CASE_ABORT: Int = 2

        @PublishedApi internal const val CASE_REOFFER: Int = 3

        private const val TAG_SHIFT: Int = 62
        private const val TAG_IDLE: Long = 0
        private const val TAG_WAKE: Long = 1
        private const val TAG_ABORT: Long = 2
        private const val TAG_REOFFER: Long = 3

        // The re-offer tag with a payload: every abort payload is a code.
        private const val ABORT_NO_CODE: Long = (TAG_REOFFER shl TAG_SHIFT) or 1
        private const val PAYLOAD: Long = (1L shl TAG_SHIFT) - 1

        /** Call me when bytes, room, an op or a settle arrives. */
        public val Idle: Next = Next(0)

        /**
         * As [Idle], and also no later than [time]. A time already past means now; a time past 2^62 ns (146 years of
         * the session's clock) is never, so it is [Idle].
         */
        public fun wakeAt(time: Nanos): Next =
            when {
                time.raw > PAYLOAD -> Idle
                else -> Next(TAG_WAKE shl TAG_SHIFT or time.raw.coerceAtLeast(0))
            }

        /**
         * Tear this stream down now with [code], or without one ([EndCode.None]) where the protocol has none. The number is
         * what travels: a host reads any [WireCode] back as a [RawCode].
         *
         * @throws CodeOutOfRange when the code is outside `0..`[RawCode.MAX].
         */
        public fun abort(code: EndCode): Next =
            when (code) {
                EndCode.None -> Next(ABORT_NO_CODE)
                is WireCode -> Next(TAG_ABORT shl TAG_SHIFT or payload(code))
            }

        /**
         * Offer me again, now, what I left unread, as though it had just arrived (honouring my last [Want]); then call
         * this again. For a wait on user code that ended in this flush (an answer to an Upgrade, a decision on a request):
         * such a wait answers [Want.More], so without this its unread bytes would wait for new ones that may never come.
         *
         * The flush that follows always runs, offered bytes or not, and sets the wake time. Answering [Reoffer] to it
         * when the re-offer read no byte and was handed no mark is a spin: the test kit fails it, and a pump
         * ends the link with an `End.Violated`.
         */
        public val Reoffer: Next = Next(TAG_REOFFER shl TAG_SHIFT)
    }
}

/** A boundary in the byte stream, in either direction. Byte-stream protocols ignore [EndOfMessage]. */
@ExperimentalSansIoApi
@JvmInline
public value class Mark private constructor(
    public val raw: Int,
) {
    override fun toString(): String =
        when (raw) {
            0 -> "Mark.None"
            1 -> "Mark.EndOfMessage"
            2 -> "Mark.Finished"
            else -> "Mark($raw)"
        }

    public companion object {
        /** No boundary here. */
        public val None: Mark = Mark(0)

        /** A message ends here (WebSocket message, a datagram-like unit). */
        public val EndOfMessage: Mark = Mark(1)

        /** That side sends no more. Inbound it is not the end: the machine may still answer; [Machine.onEnd] is last. */
        public val Finished: Mark = Mark(2)
    }
}

/** Whether a whole unit was taken or nothing changed for lack of room. Never partial. */
@ExperimentalSansIoApi
@JvmInline
public value class Put private constructor(
    public val raw: Int,
) {
    override fun toString(): String = if (raw == 0) "Put.Taken" else "Put.Full"

    public companion object {
        public val Taken: Put = Put(0)
        public val Full: Put = Put(1)
    }
}
