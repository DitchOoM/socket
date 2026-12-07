package com.ditchoom.sansio

import com.ditchoom.buffer.ReadBuffer
import kotlin.jvm.JvmInline

/**
 * How a link, a stream or a session ended, with codes of type [C]: the protocol's own exhaustive code type (a sealed
 * set with an `Unrecognized(raw)` leaf, or an application's sealed type), so a `when` on a code needs no `else`. sans-io
 * ships no codes; a layer that has none uses [Unit]. Branch as coarsely or as finely as needed: `is End.ByPeer` and
 * `is End.Failed` work whatever [C] is. Every level is frozen; a new cause arrives as a [FailureKind] in an `Other` leaf,
 * so no `when` ever breaks.
 */
@ExperimentalSansIoApi
public sealed interface End<out C> {
    /** The peer ended it: in order, or abruptly. [reason] is the peer's text, for logs only; branch on the code. */
    public sealed interface ByPeer<out C> : End<C> {
        public val reason: PeerReason

        /**
         * The peer finished in order (FIN, END_STREAM, a WebSocket close, MQTT DISCONNECT, QUIC CONNECTION_CLOSE with
         * an application code, HTTP/2 GOAWAY) with [code], the protocol's usual one included. [trailers] are
         * [Fields.Empty] where it has none.
         */
        public class Finished<out C>(
            public val code: C,
            override val reason: PeerReason,
            public val trailers: Fields,
        ) : ByPeer<C> {
            override fun toString(): String = "End.ByPeer.Finished($code, $reason, trailers=${trailers.size})"
        }

        /** The peer reset it with [code] (RST, RESET_STREAM, STOP_SENDING, an error close). */
        public class Reset<out C>(
            public val code: C,
            override val reason: PeerReason,
        ) : ByPeer<C> {
            override fun toString(): String = "End.ByPeer.Reset($code, $reason)"
        }
    }

    /** This side ended it: finished, closed, cancelled, or a machine answered [Next.abort]. */
    public sealed interface ByUs<out C> : End<C> {
        /** This side finished in order. */
        public object Finished : ByUs<Nothing> {
            override fun toString(): String = "End.ByUs.Finished"
        }

        /** This side reset it with [code]; [Next.abort] ends a link this way, with its [ResetCode]. */
        public class Reset<out C>(
            public val code: C,
        ) : ByUs<C> {
            override fun toString(): String = "End.ByUs.Reset($code)"
        }
    }

    /** Nobody chose it: the path below, the bytes, or one of our own bounds broke it. */
    public sealed interface Failed<out C> : End<C> {
        /** The flat projection generic code (metrics, mapping) branches on. A named leaf fixes its own. */
        public val kind: FailureKind

        /** The producing layer's own typed value; [EndDetail.None] where it has nothing to add or the leaf has fields. */
        public val detail: EndDetail

        /** The path below broke. Nothing either side said was wrong. */
        public sealed interface Link : Failed<Nothing> {
            /** No link was made (resolve, dial, TLS, a QUIC handshake). */
            public class Unreachable(
                override val detail: EndDetail,
            ) : Link {
                override val kind: FailureKind get() = FailureKind.Unreachable

                override fun toString(): String = "End.Failed.Link.Unreachable($detail)"
            }

            /** There was a link and it went away. */
            public class Lost(
                override val detail: EndDetail,
            ) : Link {
                override val kind: FailureKind get() = FailureKind.Lost

                override fun toString(): String = "End.Failed.Link.Lost($detail)"
            }

            /**
             * A carrier's handshake was answered "no": the typed answer (an HTTP status, an MQTT CONNACK code) in
             * [detail], the peer's text in [reason], for logs only.
             */
            public class Refused(
                override val detail: EndDetail,
                public val reason: PeerReason,
            ) : Link {
                override val kind: FailureKind get() = FailureKind.Refused

                override fun toString(): String = "End.Failed.Link.Refused($detail, $reason)"
            }

            /** A cause of this group without a leaf of its own; [kind] may not be one a named leaf has. */
            public class Other(
                override val kind: FailureKind,
                override val detail: EndDetail,
            ) : Link {
                init {
                    refuseNamed(kind)
                }

                override fun toString(): String = "End.Failed.Link.Other($kind, $detail)"
            }
        }

        /** The bytes broke the protocol's rules. */
        public sealed interface Protocol<out C> : Failed<C> {
            /**
             * The stream finished inside a frame of kind [frame]: [receivedBytes] of the [expectedBytes] it needed had
             * arrived, both counted from the frame's first byte. Counts only: the partial bytes are never kept.
             */
            public class Truncated(
                public val frame: FrameKind,
                public val expectedBytes: Long,
                public val receivedBytes: Long,
            ) : Protocol<Nothing> {
                override val kind: FailureKind get() = FailureKind.Truncated
                override val detail: EndDetail get() = EndDetail.None

                override fun toString(): String =
                    "End.Failed.Protocol.Truncated(frame=${frame.id}, expected=$expectedBytes, received=$receivedBytes)"
            }

            /** A rule of the protocol was broken; [code] is the protocol's own for it. */
            public class Violation<out C>(
                public val code: C,
                override val detail: EndDetail,
            ) : Protocol<C> {
                override val kind: FailureKind get() = FailureKind.Violation

                override fun toString(): String = "End.Failed.Protocol.Violation($code, $detail)"
            }

            /** A cause of this group without a leaf of its own; [kind] may not be one a named leaf has. */
            public class Other(
                override val kind: FailureKind,
                override val detail: EndDetail,
            ) : Protocol<Nothing> {
                init {
                    refuseNamed(kind)
                }

                override fun toString(): String = "End.Failed.Protocol.Other($kind, $detail)"
            }
        }

        /** A bound of ours was passed. */
        public sealed interface Bound : Failed<Nothing> {
            /** The bound [which] of [bound] bytes was passed where the peer cannot be held. */
            public class Overrun(
                public val which: Limit,
                public val bound: Long,
            ) : Bound {
                override val kind: FailureKind get() = FailureKind.Overrun
                override val detail: EndDetail get() = EndDetail.None

                override fun toString(): String = "End.Failed.Bound.Overrun($which, bound=$bound)"
            }

            /** A machine's own deadline for [which] passed (handshake, keep-alive, close). */
            public class Deadline(
                public val which: FrameKind,
            ) : Bound {
                override val kind: FailureKind get() = FailureKind.Deadline
                override val detail: EndDetail get() = EndDetail.None

                override fun toString(): String = "End.Failed.Bound.Deadline(frame=${which.id})"
            }

            /** A cause of this group without a leaf of its own; [kind] may not be one a named leaf has. */
            public class Other(
                override val kind: FailureKind,
                override val detail: EndDetail,
            ) : Bound {
                init {
                    refuseNamed(kind)
                }

                override fun toString(): String = "End.Failed.Bound.Other($kind, $detail)"
            }
        }
    }
}

/**
 * The text a peer sent with an end (a WebSocket close reason, a QUIC CONNECTION_CLOSE reason phrase, an MQTT 5 reason
 * string). A diagnostic for logs: what a caller branches on is the typed code beside it. No text costs nothing.
 */
@ExperimentalSansIoApi
public sealed interface PeerReason {
    /** The peer sent no text. */
    public object None : PeerReason {
        override fun toString(): String = "PeerReason.None"
    }

    /**
     * The peer's text as the UTF-8 bytes it sent, position to limit. The reason owns them: a producer hands over bytes
     * it will not reuse, since an end outlives the turn it arrived in.
     */
    public class Text(
        public val bytes: ReadBuffer,
    ) : PeerReason {
        /**
         * Decodes the bytes; each call decodes again. A peer's text is untrusted: what is not well-formed UTF-8 reads as
         * U+FFFD, one per maximal bad subpart (Unicode §3.9), so a diagnostic never throws.
         */
        public fun text(): String {
            val view = bytes.slice()
            val n = view.remaining()
            val out = StringBuilder(n)
            var i = 0
            while (i < n) {
                val b0 = view[i].toInt() and 0xFF
                if (b0 < 0x80) {
                    out.append(b0.toChar())
                    i++
                    continue
                }
                // The sequence's length, its first value bits, and the range its second octet must fall in.
                val (len, lo, hi) =
                    when (b0) {
                        in 0xC2..0xDF -> Triple(2, 0x80, 0xBF)
                        0xE0 -> Triple(3, 0xA0, 0xBF)
                        in 0xE1..0xEC, 0xEE, 0xEF -> Triple(3, 0x80, 0xBF)
                        0xED -> Triple(3, 0x80, 0x9F)
                        0xF0 -> Triple(4, 0x90, 0xBF)
                        in 0xF1..0xF3 -> Triple(4, 0x80, 0xBF)
                        0xF4 -> Triple(4, 0x80, 0x8F)
                        else -> Triple(0, 0, 0)
                    }
                var cp = b0 and (0x7F shr len)
                var k = 1
                while (k < len && i + k < n) {
                    val b = view[i + k].toInt() and 0xFF
                    if (b < (if (k == 1) lo else 0x80) || b > (if (k == 1) hi else 0xBF)) break
                    cp = (cp shl 6) or (b and 0x3F)
                    k++
                }
                if (len == 0 || k < len) {
                    out.append('\uFFFD')
                    i += maxOf(1, k)
                    continue
                }
                if (cp >= 0x10000) {
                    out.append((0xD800 + ((cp - 0x10000) shr 10)).toChar())
                    out.append((0xDC00 + ((cp - 0x10000) and 0x3FF)).toChar())
                } else {
                    out.append(cp.toChar())
                }
                i += len
            }
            return out.toString()
        }

        override fun toString(): String = "PeerReason.Text(${text()})"
    }
}

/** An `Other` leaf of [End.Failed] was given [kind], which has a named leaf of its own: build that leaf instead. */
@ExperimentalSansIoApi
public class KindHasItsOwnLeaf(
    public val kind: FailureKind,
) : IllegalArgumentException()

private fun refuseNamed(kind: FailureKind) {
    when (kind) {
        FailureKind.Unreachable, FailureKind.Lost, FailureKind.Refused, FailureKind.Truncated, FailureKind.Violation,
        FailureKind.Overrun, FailureKind.Deadline,
        -> throw KindHasItsOwnLeaf(kind)
    }
}

/**
 * Why a call did not happen, answered as what the caller may do next. Exactly three groups, frozen: [Unavailable],
 * [Closed], [Rejected]. Each protocol's failure leaves implement exactly one of them; nothing outside sans-io can
 * implement [Failure] directly, so a `when` over the three groups is exhaustive in every module.
 */
@ExperimentalSansIoApi
public sealed interface Failure {
    /** The flat projection generic code (metrics, interceptors) branches on. */
    public val kind: FailureKind

    /** Might work later on this connection: overloaded, rate-limited, reconnecting. */
    @ExperimentalSansIoApi
    public interface Unavailable : Failure

    /** This session or connection has ended, as [end] says: a new one might work. */
    @ExperimentalSansIoApi
    public interface Closed : Failure {
        public val end: End<*>
    }

    /** This request will never succeed as asked: refused, unauthorized, malformed, unsupported. */
    @ExperimentalSansIoApi
    public interface Rejected : Failure
}

/**
 * The one open set of causes, for [End.Failed] and [Failure] alike. A later release may add kinds, so a `when` on it
 * keeps an `else`. Ids 0…0xFFFF belong to sans-io; a protocol's own kinds carry its prefix in the upper half.
 */
@ExperimentalSansIoApi
@JvmInline
public value class FailureKind(
    public val id: Int,
) {
    override fun toString(): String =
        when (this) {
            Unreachable -> "Unreachable"
            Lost -> "Lost"
            Refused -> "Refused"
            Truncated -> "Truncated"
            Violation -> "Violation"
            Codec -> "Codec"
            Overrun -> "Overrun"
            Deadline -> "Deadline"
            LimitExceeded -> "LimitExceeded"
            Busy -> "Busy"
            NotProcessed -> "NotProcessed"
            RetryBudgetExhausted -> "RetryBudgetExhausted"
            HandlerFailed -> "HandlerFailed"
            Ended -> "Ended"
            Untrusted -> "Untrusted"
            else -> "FailureKind($id)"
        }

    public companion object {
        /** No link was made. */
        public val Unreachable: FailureKind = FailureKind(1)

        /** There was a link and it went away. */
        public val Lost: FailureKind = FailureKind(2)

        /** A handshake was answered "no". */
        public val Refused: FailureKind = FailureKind(3)

        /** The stream finished inside a frame. */
        public val Truncated: FailureKind = FailureKind(4)

        /** A rule of the protocol was broken. */
        public val Violation: FailureKind = FailureKind(5)

        /** A value could not be encoded or decoded. */
        public val Codec: FailureKind = FailureKind(6)

        /** A byte bound was passed where the peer cannot be held. */
        public val Overrun: FailureKind = FailureKind(7)

        /** A deadline passed. */
        public val Deadline: FailureKind = FailureKind(8)

        /** A request asked for more than a [Limits] bound allows. */
        public val LimitExceeded: FailureKind = FailureKind(9)

        /** A queue, window or quota is full right now. */
        public val Busy: FailureKind = FailureKind(10)

        /** The peer said it did not act on it (GOAWAY, REFUSED_STREAM). */
        public val NotProcessed: FailureKind = FailureKind(11)

        /** Retrying would pass the retry budget. */
        public val RetryBudgetExhausted: FailureKind = FailureKind(12)

        /** User code handling it threw. */
        public val HandlerFailed: FailureKind = FailureKind(13)

        /** The object the call was made on had ended. */
        public val Ended: FailureKind = FailureKind(14)

        /** A secure link was refused because the peer's identity (its certificate chain) was not trusted. */
        public val Untrusted: FailureKind = FailureKind(15)
    }
}

/** A typed detail of an [End.Failed]. Transports, carriers and machines implement it with their own values. */
@ExperimentalSansIoApi
public interface EndDetail {
    /** Nothing to add. */
    public object None : EndDetail {
        override fun toString(): String = "EndDetail.None"
    }
}

/** A protocol's frame kind; each protocol declares its own constants. */
@ExperimentalSansIoApi
@JvmInline
public value class FrameKind(
    public val id: Int,
)

/** Metadata by index over borrowed bytes (headers, trailers, gRPC `-bin` values), valid until the call that handed it returns. */
@ExperimentalSansIoApi
public interface Fields {
    public val size: Int

    public fun name(index: Int): FieldName

    public fun value(index: Int): ReadBuffer

    public companion object {
        /** No fields. */
        public val Empty: Fields =
            object : Fields {
                override val size: Int get() = 0

                override fun name(index: Int): FieldName = throw FieldIndexOutOfRange(index, 0)

                override fun value(index: Int): ReadBuffer = throw FieldIndexOutOfRange(index, 0)

                override fun toString(): String = "Fields.Empty"
            }
    }
}

/** Adds fields, text or binary. */
@ExperimentalSansIoApi
public interface FieldsWriter {
    public fun add(
        name: FieldName,
        value: CharSequence,
    )

    public fun addBinary(
        name: FieldName,
        value: ReadBuffer,
    )
}

/** A field's name, as the protocol spells it. */
@ExperimentalSansIoApi
@JvmInline
public value class FieldName(
    public val text: String,
)

/** [Fields.name] or [Fields.value] was asked for [index] of fields that hold [size]. */
@ExperimentalSansIoApi
public class FieldIndexOutOfRange(
    public val index: Int,
    public val size: Int,
) : IndexOutOfBoundsException()
