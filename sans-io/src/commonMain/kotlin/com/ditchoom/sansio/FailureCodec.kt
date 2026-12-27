package com.ditchoom.sansio

import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.RefusedDial
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.UserAction
import com.ditchoom.outcome.Wait
import com.ditchoom.outcome.WireCode
import kotlin.time.Duration.Companion.nanoseconds

/**
 * How a [Failure] is kept in a file. The ends every protocol shares are kept as themselves, with their codes as [RawCode]s
 * (the number is what travels). A failure of a protocol's own type (a `Violated` leaf, a `Busy`) cannot come back as its
 * class, so it comes back as a stand-in of its branch of the tree that prints exactly what it printed and has its [Failure.kind]: a replay
 * compares text, and a machine or an app that branches on the branch (`is End.Violated`) or on the kind branches the same.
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

    // Up to v10, which kept what a failure said of dialing again and not its kind: "may work later" and "cannot work as sent".
    private const val UNAVAILABLE = 10
    private const val REJECTED = 11
    private const val VIOLATED = 12

    // Since v7.
    private const val LOST_FOR_GOOD = 13
    private const val UNAVAILABLE_NOT_AS_IS = 14

    // Since v8: a loss and the failure behind it.
    private const val LOST_FOR_A_CAUSE = 15

    // From v8 to v10: a rejection that another network may not give. An older file has REJECTED for it, which gives up.
    private const val REJECTED_ON_THIS_NETWORK = 16

    // Since v11: the kind beside what was printed, and beside a code or a broken rule where it is not the usual one.
    private const val FAILED = 17
    private const val ANSWERED = 18
    private const val PEER_CLOSED_OF_KIND = 19
    private const val PEER_RESET_OF_KIND = 20
    private const val VIOLATED_OF_KIND = 21

    /** The newest kind of failure a file of format [version] can hold. */
    private fun newestIn(version: Int): Int =
        when {
            version < 7 -> VIOLATED
            version < 8 -> UNAVAILABLE_NOT_AS_IS
            version < 11 -> REJECTED_ON_THIS_NETWORK
            else -> VIOLATED_OF_KIND
        }

    fun tagOf(failure: Failure): Int =
        // Compared with the value, not asked with `is`: a finer kind is not the usual one, and is written beside the end.
        when (failure) {
            End.PeerFinished -> PEER_FINISHED
            End.WeFinished -> WE_FINISHED
            is End.PeerClosed -> if (failure.kind == FailureKind.noConnection) PEER_CLOSED else PEER_CLOSED_OF_KIND
            is End.PeerReset -> if (failure.kind == FailureKind.noConnection) PEER_RESET else PEER_RESET_OF_KIND
            is End.WeClosed -> WE_CLOSED
            is End.WeReset -> WE_RESET
            is End.Lost ->
                when (failure.cause) {
                    is LossCause.Failed -> LOST_FOR_A_CAUSE
                    LossCause.Unnamed -> if (failure.kind is FailureKind.Declined) LOST_FOR_GOOD else LOST
                }
            is End.Truncated -> TRUNCATED
            is End.Overrun -> OVERRUN
            is End.Threw -> THREW
            is End.Violated -> if (failure.kind == FailureKind.peerBroken) VIOLATED else VIOLATED_OF_KIND
            is RefusedDial -> ANSWERED
            else -> FAILED
        }

    /** The text a failure keeps in a file where a secret could be; empty for one that keeps none. */
    fun textOf(failure: Failure): String =
        when (failure) {
            is End.PeerClosed ->
                when (val reason = failure.reason) {
                    PeerReason.None -> ""
                    is PeerReason.Text -> reason.text
                }
            is End.Threw, is End.Violated -> failure.toString()
            is End.Lost ->
                when (val cause = failure.cause) {
                    LossCause.Unnamed -> ""
                    is LossCause.Failed -> textOf(cause.failure)
                }
            is End -> ""
            else -> failure.toString()
        }

    /** Whether [textOf] is the failure's whole printed text, so that a failure with other text is a stand-in of its branch. */
    fun isOwnClass(failure: Failure): Boolean =
        failure !is End ||
            failure is End.Threw ||
            failure is End.Violated ||
            (failure is End.Lost && failure.cause !== LossCause.Unnamed)

    /** [failure] with [text] where [textOf] was: the same class for a peer's reason, a stand-in of its branch for the others. */
    fun restated(
        failure: Failure,
        text: String,
    ): Failure =
        when (failure) {
            is End.PeerClosed -> End.PeerClosed(failure.code, PeerReason.of(text))
            is End.Threw -> End.Threw(RecordedCause(text))
            is End.Violated -> RecordedViolation(text, failure.code, failure.spec, failure.path, failure.at, failure.kind)
            is End.Lost ->
                when (val cause = failure.cause) {
                    LossCause.Unnamed -> failure
                    is LossCause.Failed -> End.Lost(failure.why, LossCause.Failed(restated(cause.failure, text)))
                }
            is End -> failure
            is RefusedDial -> RecordedAnswer(text, failure.kind)
            else -> RecordedFailure(text, failure.kind)
        }

    fun write(
        sink: FileSink,
        failure: Failure,
    ) {
        val tag = tagOf(failure)
        sink.byte(tag)
        when (failure) {
            End.PeerFinished, End.WeFinished -> Unit
            is End.PeerClosed -> {
                if (tag == PEER_CLOSED_OF_KIND) KindCodec.write(sink, failure.kind)
                sink.endCode(failure.code)
                sink.text(
                    when (val reason = failure.reason) {
                        PeerReason.None -> ""
                        is PeerReason.Text -> reason.text
                    },
                )
            }
            is End.PeerReset -> {
                if (tag == PEER_RESET_OF_KIND) KindCodec.write(sink, failure.kind)
                sink.endCode(failure.code)
            }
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
                if (tag == VIOLATED_OF_KIND) KindCodec.write(sink, failure.kind)
                sink.text(failure.toString())
                sink.varint(failure.code.wire)
                sink.text(failure.spec.text)
                sink.text(failure.path)
                sink.varint(failure.at.id.toLong())
            }
            else -> {
                KindCodec.write(sink, failure.kind)
                sink.text(failure.toString())
            }
        }
    }

    /** The failure at [c] in a file of format [version]. */
    fun read(
        c: Cursor,
        version: Int,
    ): Failure {
        val tag = tag(c, version)
        if (tag != LOST_FOR_A_CAUSE) return readKind(c, tag)
        val why = c.int()
        // Nothing nests: the failure behind a loss is no loss, so a file that says otherwise cannot make the reader go deeper and deeper.
        return when (val behind = tag(c, version)) {
            LOST, LOST_FOR_GOOD, LOST_FOR_A_CAUSE -> throw Damage("a loss whose cause is of kind $behind, which is a loss itself")
            else -> End.Lost(LossKind(why), LossCause.Failed(readKind(c, behind)))
        }
    }

    private fun tag(
        c: Cursor,
        version: Int,
    ): Int {
        val tag = c.byte()
        if (tag > newestIn(version)) throw Damage("a failure of kind $tag, which the file's version does not have")
        return tag
    }

    private fun readKind(
        c: Cursor,
        tag: Int,
    ): Failure =
        when (tag) {
            PEER_FINISHED -> End.PeerFinished
            WE_FINISHED -> End.WeFinished
            PEER_CLOSED -> End.PeerClosed(c.endCode(), PeerReason.of(c.text()))
            PEER_CLOSED_OF_KIND -> KindCodec.read(c).let { End.PeerClosed(c.endCode().of(it), PeerReason.of(c.text())) }
            PEER_RESET -> End.PeerReset(c.endCode())
            PEER_RESET_OF_KIND -> KindCodec.read(c).let { End.PeerReset(c.endCode().of(it)) }
            WE_CLOSED -> End.WeClosed(c.endCode())
            WE_RESET -> End.WeReset(c.endCode())
            LOST -> End.Lost(LossKind(c.int()))
            LOST_FOR_GOOD -> End.Lost.refusedForGood(LossKind(c.int()))
            TRUNCATED -> End.Truncated(FrameKind(c.int()), c.varint(), c.varint())
            OVERRUN -> End.Overrun(Limit(c.int()), c.varint())
            THREW -> End.Threw(RecordedCause(c.text()))
            // What an older file says of dialing again, in the words of today: a replay of it dials when the live session did.
            UNAVAILABLE -> RecordedFailure(c.text(), FailureKind.noConnection)
            UNAVAILABLE_NOT_AS_IS -> RecordedAnswer(c.text(), FailureKind.declined)
            REJECTED -> RecordedFailure(c.text(), FailureKind.wrongCall)
            REJECTED_ON_THIS_NETWORK -> RecordedFailure(c.text(), FailureKind.notSecure)
            FAILED -> KindCodec.read(c).let { RecordedFailure(c.text(), it) }
            ANSWERED -> KindCodec.read(c).let { RecordedAnswer(c.text(), it) }
            VIOLATED -> violation(c, FailureKind.peerBroken)
            VIOLATED_OF_KIND -> violation(c, KindCodec.read(c))
            else -> throw Damage("a failure of kind $tag")
        }

    private fun violation(
        c: Cursor,
        kind: FailureKind,
    ): RecordedViolation = RecordedViolation(c.text(), RawCode(c.wire()), SpecRef(c.text()), c.text(), FrameKind(c.int()), kind)

    private fun EndCode.of(kind: FailureKind): EndCode =
        when (this) {
            EndCode.None -> throw Damage("a kind beside an end without a code")
            is WireCode -> RawCode.recorded(wire, kind)
        }
}

/** How a [FailureKind] is kept in a file: a number, and what the kind carries. */
@OptIn(InternalOutcomeApi::class)
internal object KindCodec {
    private const val OFFLINE = 0
    private const val NO_CONNECTION = 1
    private const val TOO_SLOW = 2
    private const val BUSY = 3
    private const val BUSY_FOR = 4
    private const val NOT_SECURE = 5
    private const val NEEDS_USER = 6
    private const val DECLINED = 7
    private const val LOGIN_NEEDED = 8
    private const val PEER_BROKEN = 9
    private const val WRONG_CALL = 10
    private const val STOPPED = 11
    private const val UNEXPECTED = 12

    fun write(
        sink: FileSink,
        kind: FailureKind,
    ) {
        when (kind) {
            is FailureKind.Offline -> sink.byte(OFFLINE)
            is FailureKind.NoConnection -> sink.byte(NO_CONNECTION)
            is FailureKind.TooSlow -> sink.byte(TOO_SLOW)
            is FailureKind.Busy ->
                when (val wait = kind.wait) {
                    Wait.Unstated -> sink.byte(BUSY)
                    is Wait.AtLeast -> {
                        sink.byte(BUSY_FOR)
                        sink.varint(wait.time.inWholeNanoseconds)
                    }
                }
            is FailureKind.NotSecure -> sink.byte(NOT_SECURE)
            is FailureKind.NeedsUser -> {
                sink.byte(NEEDS_USER)
                sink.varint(kind.action.id.toLong())
            }
            is FailureKind.Declined.LoginNeeded -> sink.byte(LOGIN_NEEDED)
            is FailureKind.Declined -> sink.byte(DECLINED)
            is FailureKind.PeerBroken -> sink.byte(PEER_BROKEN)
            is FailureKind.WrongCall -> sink.byte(WRONG_CALL)
            is FailureKind.Stopped -> sink.byte(STOPPED)
            is FailureKind.Unexpected -> sink.byte(UNEXPECTED)
        }
    }

    fun read(c: Cursor): FailureKind =
        when (val number = c.byte()) {
            OFFLINE -> FailureKind.offline
            NO_CONNECTION -> FailureKind.noConnection
            TOO_SLOW -> FailureKind.tooSlow
            BUSY -> FailureKind.busy
            BUSY_FOR -> FailureKind.busy(Wait.AtLeast(c.varint().nanoseconds))
            NOT_SECURE -> FailureKind.notSecure
            NEEDS_USER -> FailureKind.needsUser(UserAction.recorded(c.int()))
            DECLINED -> FailureKind.declined
            LOGIN_NEEDED -> FailureKind.loginNeeded
            PEER_BROKEN -> FailureKind.peerBroken
            WRONG_CALL -> FailureKind.wrongCall
            STOPPED -> FailureKind.stopped
            UNEXPECTED -> FailureKind.unexpected
            else -> throw Damage("a kind of failure numbered $number")
        }
}

/** What a thrown cause is when it is read back: only what was printed of it. */
internal class RecordedCause(
    private val text: String,
) : RuntimeException(text) {
    override fun toString(): String = text
}

/** What was printed of a failure of a protocol's own type, and its [kind]. */
@OptIn(ProtocolAuthor::class)
internal class RecordedFailure(
    private val text: String,
    override val kind: FailureKind,
) : Failure {
    override fun toString(): String = text
}

/** What was printed of a [RefusedDial], and its [kind]: a replay dials as slowly as the live session did. */
@OptIn(InternalOutcomeApi::class, ProtocolAuthor::class)
internal class RecordedAnswer(
    private val text: String,
    override val kind: FailureKind,
) : RefusedDial {
    override fun toString(): String = text
}

/** A protocol's own violation as it was printed, with the code, the rule and where it was found; it keeps no evidence. */
internal class RecordedViolation(
    private val text: String,
    override val code: WireCode,
    override val spec: SpecRef,
    override val path: String,
    override val at: FrameKind,
    override val kind: FailureKind,
) : End.Violated {
    override val evidence: Evidence get() = Evidence.None

    override fun toString(): String = text
}
