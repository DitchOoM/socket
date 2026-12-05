package com.ditchoom.sansio

import kotlin.jvm.JvmInline

/**
 * How the stream below ended. [code] is the producing layer's code ([ResetCode] zero when it has none) and [detail] is
 * its own typed value, [EndDetail.None] when it has nothing to add; never text.
 */
@ExperimentalSansIoApi
public class LinkEnd(
    public val kind: EndKind,
    public val code: ResetCode,
    public val detail: EndDetail,
) {
    override fun toString(): String = "LinkEnd($kind, code=${code.raw}, $detail)"
}

/**
 * The kind of a [LinkEnd]. An open set: a later release may add kinds, so a `when` on it keeps an `else`. Ids
 * 0…0xFFFF belong to sans-io; a protocol's own kinds carry its prefix in the upper half.
 */
@ExperimentalSansIoApi
@JvmInline
public value class EndKind(
    public val id: Int,
) {
    override fun toString(): String =
        when (this) {
            PeerFinished -> "PeerFinished"
            PeerReset -> "PeerReset"
            Lost -> "Lost"
            Unreachable -> "Unreachable"
            Refused -> "Refused"
            Local -> "Local"
            Overrun -> "Overrun"
            Truncated -> "Truncated"
            else -> "EndKind($id)"
        }

    public companion object {
        /** Both directions finished in order. */
        public val PeerFinished: EndKind = EndKind(0)

        /** The peer reset the stream. */
        public val PeerReset: EndKind = EndKind(1)

        /** The link was lost (no answer, the path went away). */
        public val Lost: EndKind = EndKind(2)

        /** The peer could not be reached. */
        public val Unreachable: EndKind = EndKind(3)

        /** A carrier's handshake was answered "no" (an HTTP status in [LinkEnd.detail]). */
        public val Refused: EndKind = EndKind(4)

        /** This side closed or aborted. */
        public val Local: EndKind = EndKind(5)

        /** A byte bound was passed where the peer cannot be held ([LinkEnd.detail] is an [Overrun]). */
        public val Overrun: EndKind = EndKind(6)

        /** The stream finished inside a frame ([LinkEnd.detail] is a [Truncation]). */
        public val Truncated: EndKind = EndKind(7)
    }
}

/** A typed detail of a [LinkEnd]. Transports, carriers and machines implement it with their own values. */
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

/**
 * The stream finished inside a frame of kind [frame]: [receivedBytes] of the [expectedBytes] the frame needed had
 * arrived, both counted from the frame's first byte. Counts only: the partial bytes are never kept.
 */
@ExperimentalSansIoApi
public class Truncation(
    public val frame: FrameKind,
    public val expectedBytes: Long,
    public val receivedBytes: Long,
) : EndDetail {
    override fun toString(): String = "Truncation(frame=${frame.id}, expected=$expectedBytes, received=$receivedBytes)"
}

/** The bound [which] of [bound] was passed where the peer cannot be held. */
@ExperimentalSansIoApi
public class Overrun(
    public val which: Limit,
    public val bound: Long,
) : EndDetail {
    override fun toString(): String = "Overrun($which, bound=$bound)"
}
