@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.LentBuffer
import com.ditchoom.socket.quic.LentSend
import com.ditchoom.socket.quic.StreamRoom
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.observe.Published
import kotlinx.coroutines.CancellableContinuation
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A stream's one sender: no sending call, one under way, or that call waiting for what it [Waiting.wants]. A sending
 * call takes it [Free] to [Sending] and gives it back when it returns; only the call that holds it waits, so there is
 * never a wait without a sender, nor two.
 */
internal sealed interface OutboxSender {
    data object Free : OutboxSender

    data object Sending : OutboxSender

    class Waiting(
        val caller: CancellableContinuation<StreamRoom>,
        val wants: OutboxWants,
    ) : OutboxSender
}

/** Whether a sending call took the stream's sender, or another call holds it. */
internal enum class SenderClaim { Taken, Busy }

/**
 * A stream's one-sender gate: a sending call [claim]s it and [release]s it on every way out; the holder alone [park]s on
 * it to wait, and a wake [unpark]s that wait. Lock-free: one atomic state, changed by store or compare-and-set.
 */
@Published
internal class SenderGate {
    private val state = AtomicReference<OutboxSender>(OutboxSender.Free)

    /** Takes the sender for one sending call, which gives it back with [release]; never waits. */
    fun claim(): SenderClaim = if (state.compareAndSet(OutboxSender.Free, OutboxSender.Sending)) SenderClaim.Taken else SenderClaim.Busy

    /** The call that [claim]ed the sender returns: its wait, if any, was already withdrawn or answered. */
    fun release() = state.store(OutboxSender.Free)

    /** [block] as one sending call holding the sender, given back on every way out; [busy] when another holds it. */
    inline fun <R> held(
        busy: () -> R,
        block: () -> R,
    ): R {
        if (claim() == SenderClaim.Busy) return busy()
        try {
            return block()
        } finally {
            release()
        }
    }

    /** The sender, and its wait for room or for our FIN if it waits. */
    fun now(): OutboxSender = state.load()

    /** The holding sender parks: only it moves the sender off [OutboxSender.Sending]. */
    fun park(waiting: OutboxSender.Waiting) = state.store(waiting)

    /** Takes [was]'s park back, if it is still the one here; true for the one taker of a wake. */
    fun unpark(was: OutboxSender): Boolean = state.compareAndSet(was, OutboxSender.Sending)
}

/** Whether a sending call's first try gives the sender back, or passes it on, held, to the step that waits. */
internal enum class SenderHand { GivesBack, PassesOn }

/**
 * [block], a sending call's first try, by the call holding the sender: the sender is given back on every way out,
 * unless [passesOn] says the try's answer leaves a wait to the suspending step, which takes the sender, held.
 */
internal inline fun <R> SenderGate.firstTry(
    passesOn: (R) -> Boolean,
    block: () -> R,
): R {
    var hand = SenderHand.GivesBack
    try {
        return block().also { if (passesOn(it)) hand = SenderHand.PassesOn }
    } finally {
        when (hand) {
            SenderHand.GivesBack -> release()
            SenderHand.PassesOn -> Unit
        }
    }
}

internal val SENDER_BUSY: StreamSend = StreamSend.NotSent.SenderBusy
internal val WRITE_BUSY: StreamWrite = StreamWrite.NotWritten.SenderBusy

/** What queueing as the sender came to: [All] taken, a [Part] or none for want of room, or the direction [Ended]. */
internal sealed interface Queued {
    /** An answer that leaves nothing to wait for: all that asking for our FIN can come to. */
    sealed interface Settled : Queued

    data object All : Settled

    data object Part : Queued

    /** The direction is over, as [why] says. */
    sealed interface Ended :
        Settled,
        SendOpen

    /** This side finished or reset the direction. */
    data object FinishedHere : Ended
}

/** Whether the direction takes bytes now: it [Takes] them, or it is [Queued.Ended]. */
internal sealed interface SendOpen {
    data object Takes : SendOpen
}

/** Why the direction is over. */
internal fun Queued.Ended.why(): StreamSend.NotSent.Over =
    when (this) {
        is Queued.FinishedHere -> StreamSend.NotSent.Finished
        is OutboxState.Over -> why
    }

/** What a send answers for [this], with [full] the stream's one answer for want of room. */
internal fun Queued.answer(full: StreamSend.NotSent.WindowFull): StreamSend =
    when (this) {
        is Queued.All -> StreamSend.Sent
        is Queued.Part -> full
        is Queued.Ended -> why()
    }

/** What a hand-over of [lent] answers for [this]: taken whole, or refused whole with [lent] the caller's again. */
internal fun Queued.lent(
    lent: LentBuffer,
    full: StreamSend.NotSent.WindowFull,
): LentSend =
    when (this) {
        is Queued.All -> LentSend.Sent
        is Queued.Part -> LentSend.NotSent(lent, full)
        is Queued.Ended -> LentSend.NotSent(lent, why())
    }

/** A hand-over refused for another call sending on the stream: [lent] is the caller's again, untouched. */
internal fun lentBusy(lent: LentBuffer): LentSend = LentSend.NotSent(lent, StreamSend.NotSent.SenderBusy)
