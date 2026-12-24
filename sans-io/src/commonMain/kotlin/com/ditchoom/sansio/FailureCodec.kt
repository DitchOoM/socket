package com.ditchoom.sansio

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.ReplayedRejected
import com.ditchoom.outcome.ReplayedUnavailable
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.Unavailable
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.redialAdvice

/**
 * How a [Failure] is kept in a file. The ends every protocol shares are kept as themselves, with their codes as [RawCode]s
 * (the number is what travels). A failure of a protocol's own type (a `Violated` leaf, a `Busy`) cannot come back as its
 * class, so it comes back as a stand-in of its branch of the tree that prints exactly what it printed: a replay compares
 * text, and a machine that branches on the branch (`is End.Violated`) branches the same.
 */
@OptIn(InternalOutcomeApi::class)
internal object FailureCodec {
    private const val PEER_FINISHED = 0
    private const val WE_FINISHED = 1
    private const val PEER_CLOSED = 2
    private const val PEER_RESET = 3
    private const val WE_CLOSED = 4
    private const val WE_RESET = 5
    private const val LOST = 6
    private const val TRUNCATED = 7
    private const val OVERRUN = 8
    private const val THREW = 9
    private const val UNAVAILABLE = 10
    private const val REJECTED = 11
    private const val VIOLATED = 12

    // Since v7.
    private const val LOST_FOR_GOOD = 13
    private const val UNAVAILABLE_NOT_AS_IS = 14

    // Since v8, the version being made: a loss and the failure behind it. What it says of dialing again is not written beside them, it is
    // the cause's kind: UNAVAILABLE_NOT_AS_IS and REJECTED say "not as it is", UNAVAILABLE says "transient", REJECTED_ON_THIS_NETWORK says
    // "on a network change" (LossCause.redial).
    private const val LOST_FOR_A_CAUSE = 15

    // Since v8: a rejection that another network may not give. An older file has REJECTED for it, which gives up.
    private const val REJECTED_ON_THIS_NETWORK = 16

    /** The newest kind of failure a file of format [version] can hold. */
    private fun newestIn(version: Int): Int =
        when {
            version < 7 -> VIOLATED
            version < 8 -> UNAVAILABLE_NOT_AS_IS
            else -> REJECTED_ON_THIS_NETWORK
        }

    fun tagOf(failure: Failure): Int =
        when (failure) {
            End.PeerFinished -> PEER_FINISHED
            End.WeFinished -> WE_FINISHED
            is End.PeerClosed -> PEER_CLOSED
            is End.PeerReset -> PEER_RESET
            is End.WeClosed -> WE_CLOSED
            is End.WeReset -> WE_RESET
            is End.Lost ->
                when (failure.cause) {
                    is LossCause.Failed -> LOST_FOR_A_CAUSE
                    LossCause.Unnamed -> if (failure.retry === FailureFacts.Retry.NotAsIs) LOST_FOR_GOOD else LOST
                }
            is End.Truncated -> TRUNCATED
            is End.Overrun -> OVERRUN
            is End.Threw -> THREW
            is End.Violated -> VIOLATED
            is Unavailable -> if (failure.redialAdvice === FailureFacts.Retry.NotAsIs) UNAVAILABLE_NOT_AS_IS else UNAVAILABLE
            is Rejected -> if (failure.redialAdvice === FailureFacts.Retry.OnNetworkChange) REJECTED_ON_THIS_NETWORK else REJECTED
        }

    /** The text a failure keeps in a file where a secret could be; empty for one that keeps none. */
    fun textOf(failure: Failure): String =
        when (failure) {
            is End.PeerClosed ->
                when (val reason = failure.reason) {
                    PeerReason.None -> ""
                    is PeerReason.Text -> reason.text
                }
            is End.Threw, is End.Violated, is Unavailable, is Rejected -> failure.toString()
            is End.Lost ->
                when (val cause = failure.cause) {
                    LossCause.Unnamed -> ""
                    is LossCause.Failed -> textOf(cause.failure)
                }
            else -> ""
        }

    /** Whether [textOf] is the failure's whole printed text, so that a failure with other text is a stand-in of its branch. */
    fun isOwnClass(failure: Failure): Boolean =
        failure is End.Threw ||
            failure is End.Violated ||
            failure is Unavailable ||
            failure is Rejected ||
            (failure is End.Lost && failure.cause !== LossCause.Unnamed)

    /** [failure] with [text] where [textOf] was: the same class for a peer's reason, a stand-in of its branch for the others. */
    fun restated(
        failure: Failure,
        text: String,
    ): Failure =
        when (failure) {
            is End.PeerClosed -> End.PeerClosed(failure.code, PeerReason.of(text))
            is End.Threw -> End.Threw(RecordedCause(text))
            is End.Violated -> RecordedViolation(text, failure.code, failure.spec, failure.path, failure.at)
            is Unavailable -> RecordedUnavailable(text, failure.redialAdvice)
            is Rejected -> RecordedRejected(text, failure.redialAdvice)
            is End.Lost ->
                when (val cause = failure.cause) {
                    LossCause.Unnamed -> failure
                    is LossCause.Failed -> End.Lost(failure.why, restatedCause(cause, text))
                }
            else -> failure
        }

    private fun restatedCause(
        cause: LossCause.Failed,
        text: String,
    ): LossCause.Failed =
        when (cause) {
            is LossCause.ByUnavailable -> LossCause.ByUnavailable(RecordedUnavailable(text, cause.redial))
            is LossCause.ByRejected -> LossCause.ByRejected(RecordedRejected(text, cause.redial))
        }

    fun write(
        sink: FileSink,
        failure: Failure,
    ) {
        sink.byte(tagOf(failure))
        when (failure) {
            End.PeerFinished, End.WeFinished -> Unit
            is End.PeerClosed -> {
                sink.endCode(failure.code)
                sink.text(
                    when (val reason = failure.reason) {
                        PeerReason.None -> ""
                        is PeerReason.Text -> reason.text
                    },
                )
            }
            is End.PeerReset -> sink.endCode(failure.code)
            is End.WeClosed -> sink.endCode(failure.code)
            is End.WeReset -> sink.endCode(failure.code)
            is End.Lost -> {
                sink.varint(failure.why.id.toLong())
                when (val cause = failure.cause) {
                    LossCause.Unnamed -> Unit
                    is LossCause.Failed -> write(sink, cause.failure)
                }
            }
            is End.Truncated -> {
                sink.varint(failure.at.id.toLong())
                sink.varint(failure.expectedBytes)
                sink.varint(failure.receivedBytes)
            }
            is End.Overrun -> {
                sink.varint(failure.which.id.toLong())
                sink.varint(failure.bound)
            }
            is End.Threw -> sink.text(failure.toString())
            is End.Violated -> {
                sink.text(failure.toString())
                sink.varint(failure.code.wire)
                sink.text(failure.spec.text)
                sink.text(failure.path)
                sink.varint(failure.at.id.toLong())
            }
            is Unavailable -> sink.text(failure.toString())
            is Rejected -> sink.text(failure.toString())
        }
    }

    /** The failure at [c] in a file of format [version]. */
    fun read(
        c: Cursor,
        version: Int,
    ): Failure {
        val tag = c.byte()
        if (tag > newestIn(version)) throw Damage("a failure of kind $tag, which the file's version does not have")
        return readKind(c, tag, version)
    }

    // A loss's cause is a failure that is no end (its type cannot hold one): its tag is one of those four, and nothing nests.
    private fun readCause(c: Cursor): LossCause.Failed =
        when (val tag = c.byte()) {
            UNAVAILABLE -> LossCause.ByUnavailable(RecordedUnavailable(c.text(), FailureFacts.Retry.Transient))
            UNAVAILABLE_NOT_AS_IS -> LossCause.ByUnavailable(RecordedUnavailable(c.text(), FailureFacts.Retry.NotAsIs))
            REJECTED -> LossCause.ByRejected(RecordedRejected(c.text(), FailureFacts.Retry.NotAsIs))
            REJECTED_ON_THIS_NETWORK -> LossCause.ByRejected(RecordedRejected(c.text(), FailureFacts.Retry.OnNetworkChange))
            else -> throw Damage("a loss whose cause is of kind $tag, which is no failure that is not an end")
        }

    private fun readKind(
        c: Cursor,
        tag: Int,
        version: Int,
    ): Failure =
        when (tag) {
            PEER_FINISHED -> End.PeerFinished
            WE_FINISHED -> End.WeFinished
            PEER_CLOSED -> End.PeerClosed(c.endCode(), PeerReason.of(c.text()))
            PEER_RESET -> End.PeerReset(c.endCode())
            WE_CLOSED -> End.WeClosed(c.endCode())
            WE_RESET -> End.WeReset(c.endCode())
            LOST -> End.Lost(LossKind(c.int()))
            LOST_FOR_GOOD -> End.Lost.refusedForGood(LossKind(c.int()))
            LOST_FOR_A_CAUSE -> End.Lost(LossKind(c.int()), readCause(c))
            TRUNCATED -> End.Truncated(FrameKind(c.int()), c.varint(), c.varint())
            OVERRUN -> End.Overrun(Limit(c.int()), c.varint())
            THREW -> End.Threw(RecordedCause(c.text()))
            UNAVAILABLE -> RecordedUnavailable(c.text(), FailureFacts.Retry.Transient)
            UNAVAILABLE_NOT_AS_IS -> RecordedUnavailable(c.text(), FailureFacts.Retry.NotAsIs)
            REJECTED -> RecordedRejected(c.text(), FailureFacts.Retry.NotAsIs)
            REJECTED_ON_THIS_NETWORK -> RecordedRejected(c.text(), FailureFacts.Retry.OnNetworkChange)
            VIOLATED -> RecordedViolation(c.text(), RawCode(c.wire()), SpecRef(c.text()), c.text(), FrameKind(c.int()))
            else -> throw Damage("a failure of kind $tag")
        }
}

/** What a thrown cause is when it is read back: only what was printed of it. */
internal class RecordedCause(
    private val text: String,
) : RuntimeException(text) {
    override fun toString(): String = text
}

/** What was printed of an [Unavailable], and what it said of dialing again ([redialAdvice]): a replay dials when the live session did. */
@OptIn(InternalOutcomeApi::class)
internal class RecordedUnavailable(
    private val text: String,
    override val advice: FailureFacts.Retry,
) : ReplayedUnavailable {
    override fun toString(): String = text
}

/** What was printed of a [Rejected], and what it said of dialing again ([redialAdvice]). */
@OptIn(InternalOutcomeApi::class)
internal class RecordedRejected(
    private val text: String,
    override val advice: FailureFacts.Retry,
) : ReplayedRejected {
    override fun toString(): String = text
}

/** A protocol's own violation as it was printed, with the code, the rule and where it was found; it keeps no evidence. */
internal class RecordedViolation(
    private val text: String,
    override val code: WireCode,
    override val spec: SpecRef,
    override val path: String,
    override val at: FrameKind,
) : End.Violated {
    override val evidence: Evidence get() = Evidence.None

    override fun toString(): String = text
}
