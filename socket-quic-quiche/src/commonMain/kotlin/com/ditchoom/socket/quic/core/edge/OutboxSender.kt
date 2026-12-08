@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.quic.Gone
import com.ditchoom.socket.quic.NotNow
import com.ditchoom.socket.quic.StreamRoom
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.observe.Published
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.resume
import kotlin.time.Duration

/**
 * A stream's one sender: no sending call, one under way, that call waiting for what it [Waiting.wants], or any of those with
 * calls in [Lined] for their turn. A sending call takes it [Free] to [Sending] and gives it back, to the first in line if
 * there is one; only the call that holds it waits, so there is never a wait without a sender, nor two.
 */
internal sealed interface OutboxSender {
    /** With nobody in line. */
    sealed interface Alone : OutboxSender

    data object Free : Alone

    sealed interface Held : Alone

    data object Sending : Held

    class Waiting(
        val caller: CancellableContinuation<StreamRoom>,
        val wants: OutboxWants,
    ) : Held

    /** [sender] holds it, and the calls of [line] get it next, the first one first. */
    class Lined(
        val sender: Held,
        val line: List<CancellableContinuation<Unit>>,
    ) : OutboxSender
}

/** Whether a sending call took the stream's sender, or another call holds it. */
internal enum class SenderClaim { Taken, Busy }

/**
 * A stream's one-sender gate: a sending call [claim]s it, or [awaitTurn]s it, and [release]s it on every way out; the holder
 * alone parks on it ([awaitRoom], [awaitFinTaken]) until its [SendOutbox] is [SendOutbox.ready], and the queue's call of
 * [wake] answers that wait. It holds no queue of bytes. Lock-free: one atomic state, changed by compare-and-set.
 */
@Published
internal class SenderGate {
    private val state = AtomicReference<OutboxSender>(OutboxSender.Free)

    /** Takes the sender for one sending call, which gives it back with [release]; never waits, nor gets ahead of the line. */
    fun claim(): SenderClaim = if (state.compareAndSet(OutboxSender.Free, OutboxSender.Sending)) SenderClaim.Taken else SenderClaim.Busy

    /** The call that holds the sender returns, its wait, if any, withdrawn or answered: the first in line holds it now. */
    fun release() {
        if (state.compareAndSet(OutboxSender.Sending, OutboxSender.Free)) return
        while (true) {
            when (val now = state.load()) {
                is OutboxSender.Lined -> {
                    val first = now.line.first()
                    // One whose wait was cancelled gives it on.
                    if (state.compareAndSet(
                            now,
                            linedOrHeld(OutboxSender.Sending, now.line.drop(1)),
                        )
                    ) {
                        return first.resume(Unit) { _, _, _ -> release() }
                    }
                }
                is OutboxSender.Free, is OutboxSender.Held -> if (state.compareAndSet(now, OutboxSender.Free)) return
            }
        }
    }

    /** Claims the sender after the calls in line for it; false when [policy]'s deadline passed first. Inline, so a free one costs no frame. */
    suspend inline fun awaitTurn(policy: WritePolicy): Boolean = claim() == SenderClaim.Taken || standInLine(policy)

    /** [awaitTurn] of a sender that another call holds. */
    suspend fun standInLine(policy: WritePolicy): Boolean {
        val deadline = deadlineOf(policy)
        if (deadline == Duration.INFINITE) {
            turn()
            return true
        }
        var held = SenderClaim.Busy
        var answered = SenderClaim.Busy
        try {
            withTimeoutOrNull(deadline) {
                turn()
                held = SenderClaim.Taken
            }
            answered = held
        } finally {
            // Cancelled with the turn just come.
            if (held != answered) release()
        }
        return answered == SenderClaim.Taken
    }

    private suspend fun turn() =
        suspendCancellableCoroutine { caller ->
            while (true) {
                val now = state.load()
                val next =
                    when (now) {
                        is OutboxSender.Free -> OutboxSender.Sending
                        is OutboxSender.Held -> OutboxSender.Lined(now, listOf(caller))
                        is OutboxSender.Lined -> OutboxSender.Lined(now.sender, now.line.filter { it.isActive } + caller)
                    }
                if (!state.compareAndSet(now, next)) continue
                if (next === OutboxSender.Sending) caller.resume(Unit) { _, _, _ -> release() }
                break
            }
        }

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
    fun now(): OutboxSender.Alone =
        when (val now = state.load()) {
            is OutboxSender.Lined -> now.sender
            is OutboxSender.Free, is OutboxSender.Held -> now
        }

    /** The holding sender parks: only it moves the sender off [OutboxSender.Sending]. */
    fun park(waiting: OutboxSender.Waiting) {
        hold(OutboxSender.Sending, waiting)
    }

    /** Takes [was]'s park back, if it is still the one here; true for the one taker of a wake. */
    fun unpark(was: OutboxSender.Held): Boolean = hold(was, OutboxSender.Sending)

    /** Moves what holds the sender from [was] to [next], whoever comes in line meanwhile; false when [was] does not hold it. */
    private fun hold(
        was: OutboxSender.Held,
        next: OutboxSender.Held,
    ): Boolean {
        if (state.compareAndSet(was, next)) return true
        while (true) {
            val now = state.load()
            val moved =
                when (now) {
                    is OutboxSender.Lined -> if (now.sender === was) OutboxSender.Lined(next, now.line) else return false
                    is OutboxSender.Free, is OutboxSender.Held -> if (now === was) next else return false
                }
            if (state.compareAndSet(now, moved)) return true
        }
    }

    /** Any thread: answers the sender's wait if what it waits for is in [outbox] now. */
    fun wake(outbox: SendOutbox) {
        val now = now()
        if (now !is OutboxSender.Waiting) return
        when (val answer = outbox.ready(now.wants)) {
            is OutboxReadiness.Now -> if (unpark(now)) now.caller.resume(answer.room)
            is OutboxReadiness.NotYet -> Unit
        }
    }
}

private fun linedOrHeld(
    sender: OutboxSender.Held,
    line: List<CancellableContinuation<Unit>>,
): OutboxSender = if (line.isEmpty()) sender else OutboxSender.Lined(sender, line)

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
    var mine: OutboxSender.Held = OutboxSender.Sending
    try {
        return suspendCancellableCoroutine { caller ->
            val waiting = OutboxSender.Waiting(caller, wants)
            mine = waiting
            StreamWatching.parked()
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

/** What a send answers for [this], with [full] the answer for want of room. */
internal inline fun Queued.answer(full: () -> NotNow.WindowFull): StreamSend =
    when (this) {
        is Queued.All -> StreamSend.Sent
        is Queued.Part -> full()
        is Queued.Ended -> why()
    }
