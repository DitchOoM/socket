@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.transferFailed
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TooLarge
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.StreamWrite
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What a send that could not finish at once goes on with: its turn to come, or the sender held since the outbox's count stood at [Held.start]. */
internal sealed interface Waits {
    data object Turn : Waits

    /** The sender held, with nothing queued yet. */
    data object HeldWhole : Waits

    class Held(
        val start: Long,
    ) : Waits
}

internal val SENDER_IN_USE = Busy(BusyKind.Sender)
internal val NO_ROOM = Busy(BusyKind.FlowWindow)

internal fun CoreSendStream.ended(written: StreamWrite): Outcome<Unit, TransferFailed> =
    when (written) {
        is StreamWrite.Written -> Outcome.Ok
        is StreamWrite.NotWritten -> Outcome.failed(transferFailed(failureOf(written)))
    }

/** [written] as the verbs' primitives answer it: [Unit], or the [Failure]. */
internal fun CoreSendStream.answer(written: StreamWrite): Any =
    when (written) {
        is StreamWrite.Written -> Unit
        is StreamWrite.NotWritten -> failureOf(written)
    }

internal fun CoreSendStream.failureOf(why: Gone.Over): End =
    when (why) {
        is Gone.Finished -> ourEnd()
        is Gone.PeerStopped -> why.failure
        is Gone.ConnectionEnded -> why.failure
    }

internal fun CoreSendStream.failureOf(why: StreamWrite.NotWritten): Failure =
    when (why) {
        is Gone.PeerStopped -> why.failure
        is Gone.ConnectionEnded -> why.failure
        is Gone.DeadlinePassed -> if (why.bytesTaken == 0L) DEADLINE_PASSED else DeadlinePassed(why.bytesTaken)
        is NotNow.SenderBusy -> SENDER_IN_USE
        is NeverThis.TooLarge -> TooLarge(why.neededBytes.inWholeBytes, why.maxBytes.inWholeBytes)
        is Gone.Finished -> ourEnd()
    }

internal fun CoreSendStream.tooLarge(needed: Int) = TooLarge(needed.toLong(), VALUE_MAX_BYTES.toLong())

/** How this side ended the direction. */
private fun CoreSendStream.ourEnd(): End =
    when (val now = verdict()) {
        is Verdict.Reset -> now.end
        is Verdict.Writing, is Verdict.Failed -> End.WeFinished
    }
