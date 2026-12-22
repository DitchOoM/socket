package com.ditchoom.sansio.testkit

import kotlin.jvm.JvmInline

/** A rule of the sans-io contract a machine broke, as the harness or [ContractSuite] saw it. An open set. */
@JvmInline
public value class ContractRule private constructor(
    public val id: Int,
) {
    override fun toString(): String =
        when (this) {
            Spin -> "Spin"
            ReadPastOffered -> "ReadPastOffered"
            WrotePastRoom -> "WrotePastRoom"
            WroteAfterFinished -> "WroteAfterFinished"
            HeldPastBound -> "HeldPastBound"
            KeptPastOffered -> "KeptPastOffered"
            Leaked -> "Leaked"
            SplitChangedResult -> "SplitChangedResult"
            NotRefusedFromHeader -> "NotRefusedFromHeader"
            UntypedEnd -> "UntypedEnd"
            ZeroRoomChangedResult -> "ZeroRoomChangedResult"
            FailureNotInOneGroup -> "FailureNotInOneGroup"
            FailureKindUnowned -> "FailureKindUnowned"
            Stalled -> "Stalled"
            LentAfterCall -> "LentAfterCall"
            else -> "ContractRule($id)"
        }

    public companion object {
        /**
         * The host would offer forever: `Want.atLeast(n)` answered with `n` bytes already unread and nothing read, or
         * `Next.Reoffer` answered after a re-offer that read no byte and was handed no mark.
         */
        public val Spin: ContractRule = ContractRule(1)

        /** `onBytes` moved the lent buffer's position outside the offered bytes. */
        public val ReadPastOffered: ContractRule = ContractRule(2)

        /** `onFlush` wrote past the room it was lent. */
        public val WrotePastRoom: ContractRule = ContractRule(3)

        /** Output after the machine cut `Mark.Finished`. */
        public val WroteAfterFinished: ContractRule = ContractRule(4)

        /** The layer below had to hold more bytes for the machine than the bound allows (unread plus kept). */
        public val HeldPastBound: ContractRule = ContractRule(5)

        /** `Inlet.keep` asked for more bytes than are unread. */
        public val KeptPastOffered: ContractRule = ContractRule(6)

        // 7 was ReleasedTwice: kept bytes are ByteSegments now, whose second close is a no-op and whose use after close
        // throws SegmentsGone, so there is no second release to report. The id is not reused.

        /** A kept slice was not released by the end of the run. */
        public val Leaked: ContractRule = ContractRule(8)

        /** Feeding the same bytes split differently gave different events or output. */
        public val SplitChangedResult: ContractRule = ContractRule(9)

        /** A frame larger than the limit was not refused by the end of its header. */
        public val NotRefusedFromHeader: ContractRule = ContractRule(10)

        /** The stream ending gave no typed end, the wrong kind, or wrong counts. */
        public val UntypedEnd: ContractRule = ContractRule(11)

        /** Output written under no or little room differed from output written with room. */
        public val ZeroRoomChangedResult: ContractRule = ContractRule(12)

        /** A failure implements more than one of `Unavailable`, `Rejected`, `End`. */
        public val FailureNotInOneGroup: ContractRule = ContractRule(13)

        /** A failure's kind is in sans-io's id range but is not one of sans-io's kinds. */
        public val FailureKindUnowned: ContractRule = ContractRule(14)

        /**
         * Bytes the machine reads when they are offered again sat unread, waiting for new ones that may never come: it
         * answered `Want.More` (or `Next.Idle`) where it could already read them, as `Next.Reoffer` says.
         */
        public val Stalled: ContractRule = ContractRule(15)

        /**
         * A slice of the lent bytes ([com.ditchoom.sansio.Inlet.bytes]) was used after the call that took it: the machine held
         * a view of bytes that are the layer below's again, instead of keeping them with `Inlet.keep`.
         */
        public val LentAfterCall: ContractRule = ContractRule(16)
    }
}

/** A machine broke [rule]; [detail] says where, in the test's own words. */
public class ContractViolation(
    public val rule: ContractRule,
    public val detail: String,
) : AssertionError() {
    override val message: String get() = "sans-io contract rule $rule broken: $detail"
}
