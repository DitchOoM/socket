@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.quic.Gone
import com.ditchoom.socket.quic.NotNow
import com.ditchoom.socket.quic.StreamRoom
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.observe.Published
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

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
 * A stream's one-sender gate: a sending call [claim]s it and [release]s it on every way out; the holder alone parks on it
 * ([awaitRoom], [awaitFinTaken]) until its [SendOutbox] is [SendOutbox.ready], and the queue's call of [wake] answers
 * that wait. It holds no queue. Lock-free: one atomic state, changed by store or compare-and-set.
 */
@Published
internal class SenderGate : SenderTurn {
    private val state = AtomicReference<OutboxSender>(OutboxSender.Free)

    /** Takes the sender for one sending call, which gives it back with [release]; never waits. */
    override fun claim(): SenderClaim = if (state.compareAndSet(OutboxSender.Free, OutboxSender.Sending)) SenderClaim.Taken else SenderClaim.Busy

    /** The call that [claim]ed the sender returns: its wait, if any, was already withdrawn or answered. */
    fun release() {
        state.store(OutboxSender.Free)
        when (val now = line.load()) {
            is SenderLine.Waits -> now.freed()
            is SenderLine.Empty -> Unit
        }
    }

    /** The calls that wait for the sender, made by the first that had to. */
    private val line = AtomicReference<SenderLine>(SenderLine.Empty)

    /** [claim], not ahead of a call that already waits for its turn. */
    fun claimInLine(): SenderClaim =
        when (val now = line.load()) {
            is SenderLine.Waits -> if (now.next.load() === SenderNext.Nobody) claim() else SenderClaim.Busy
            is SenderLine.Empty -> claim()
        }

    /** Claims the sender after the calls that wait for it already; false when [policy]'s deadline passed first. Inline, so a free one costs no frame. */
    suspend inline fun awaitTurn(policy: WritePolicy): Boolean = claimInLine() == SenderClaim.Taken || standInLine(policy)

    /** [awaitTurn] of a sender that another call holds. */
    suspend fun standInLine(policy: WritePolicy): Boolean {
        val deadline = deadlineOf(policy)
        val waits = waits()
        if (deadline == Duration.INFINITE) {
            waits.turn(this)
            return true
        }
        // The claim is made inside the timeout, so it is known to be ours whichever of the two won.
        var claimed = false
        try {
            withTimeoutOrNull(deadline) {
                waits.turn(this@SenderGate)
                claimed = true
            }
        } catch (cancelled: CancellationException) {
            if (claimed) release()
            throw cancelled
        }
        return claimed
    }

    /** The line of the calls that wait, made if it was not. */
    fun waits(): SenderLine.Waits {
        while (true) {
            when (val now = line.load()) {
                is SenderLine.Waits -> return now
                is SenderLine.Empty -> line.compareAndSet(now, SenderLine.Waits())
            }
        }
    }

    /** Whether no call holds the sender. */
    override fun isFree(): Boolean = state.load() is OutboxSender.Free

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

    /** Any thread: answers the sender's wait if what it waits for is in [outbox] now. */
    fun wake(outbox: SendOutbox) {
        val now = state.load()
        if (now !is OutboxSender.Waiting) return
        when (val answer = outbox.ready(now.wants)) {
            is OutboxReadiness.Now -> if (unpark(now)) now.caller.resume(answer.room)
            is OutboxReadiness.NotYet -> Unit
        }
    }
}

/** What the first in line asks of a sender's gate. */
internal interface SenderTurn {
    fun claim(): SenderClaim

    fun isFree(): Boolean
}

/** The call first in line for a sender. */
internal sealed interface SenderNext {
    data object Nobody : SenderNext

    /** It is about to claim: later calls stay behind it. */
    data object Claiming : SenderNext

    class Parked(
        val caller: CancellableContinuation<Unit>,
    ) : SenderNext
}

/** The calls waiting for a [SenderGate]: none so far, or in the order they came, the first of them parked on the gate. */
internal sealed interface SenderLine {
    data object Empty : SenderLine

    class Waits : SenderLine {
        private val order = Mutex()
        val next = AtomicReference<SenderNext>(SenderNext.Nobody)

        /** Suspends until it is first in line and [gate] is claimed. */
        suspend fun turn(gate: SenderTurn) =
            order.withLock {
                try {
                    next.store(SenderNext.Claiming)
                    while (gate.claim() == SenderClaim.Busy) {
                        suspendCancellableCoroutine { caller ->
                            next.store(SenderNext.Parked(caller))
                            // Released between the claim and the park, which the release did not see.
                            if (gate.isFree()) freed()
                        }
                    }
                } finally {
                    next.store(SenderNext.Nobody)
                }
            }

        /** The sender was given back: the first in line claims it. */
        fun freed() {
            val now = next.load()
            if (now is SenderNext.Parked && next.compareAndSet(now, SenderNext.Claiming)) now.caller.resume(Unit)
        }
    }
}

/** As the sender: suspends until the queue has room, or its direction is over, or [policy]'s deadline passes. */
internal suspend fun SendOutbox.awaitRoom(policy: WritePolicy): StreamRoom = awaitFor(OutboxWants.Room, deadlineOf(policy))

/** As the sender: suspends until quiche took our FIN, or the direction is over, or [policy]'s deadline passes. */
internal suspend fun SendOutbox.awaitFinTaken(policy: WritePolicy): StreamRoom = awaitFor(OutboxWants.FinTaken, deadlineOf(policy))

/** As the sender: waits on the queue's [SendOutbox.gate] for what [wants] asks, as [SendOutbox.ready] answers it. */
private suspend fun SendOutbox.awaitFor(
    wants: OutboxWants,
    deadline: Duration,
): StreamRoom {
    when (val now = ready(wants)) {
        is OutboxReadiness.Now -> return now.room
        is OutboxReadiness.NotYet -> Unit
    }
    if (deadline == Duration.INFINITE) return parkFor(wants)
    return withTimeoutOrNull(deadline) { parkFor(wants) } ?: StreamRoom.DeadlinePassed
}

/**
 * A cancelled wait installs no cancellation handler (one makes every resume allocate on the waking thread, the
 * loop's): it withdraws its park on its way out, and a wake that meets it cancelled is dropped.
 */
private suspend fun SendOutbox.parkFor(wants: OutboxWants): StreamRoom {
    var mine: OutboxSender = OutboxSender.Sending
    try {
        return suspendCancellableCoroutine { caller ->
            val waiting = OutboxSender.Waiting(caller, wants)
            mine = waiting
            gate.park(waiting)
            // The loop may have made room between the first look and the park: look again, and take the wake back if so.
            when (val now = ready(wants)) {
                is OutboxReadiness.Now -> if (gate.unpark(waiting)) caller.resume(now.room)
                is OutboxReadiness.NotYet -> Unit
            }
        }
    } finally {
        gate.unpark(mine)
    }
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

internal val SENDER_BUSY: StreamSend = NotNow.SenderBusy
internal val WRITE_BUSY: StreamWrite = NotNow.SenderBusy

/** What queueing as the sender came to: [All] taken, a [Part] or none for want of room, or the direction [Ended]. */
internal sealed interface Queued : Placed {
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
internal fun Queued.Ended.why(): Gone.Over =
    when (this) {
        is Queued.FinishedHere -> Gone.Finished
        is OutboxState.Over -> why
    }

/** What a send answers for [this], with [full] the stream's one answer for want of room. */
internal fun Queued.answer(full: NotNow.WindowFull): StreamSend =
    when (this) {
        is Queued.All -> StreamSend.Sent
        is Queued.Part -> full
        is Queued.Ended -> why()
    }
