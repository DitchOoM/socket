@file:OptIn(ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.StreamRoom
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.StreamWrite
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonDisposableHandle
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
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

    /**
     * The holder waits for [wants], at most [bound], as the [epoch]th wait of its stream. [watch] is the watch of the
     * caller's job, made before this was published: the job's cancellation names this wait's [epoch]. Whichever of the
     * loop's answer, the bound passing on the loop and the cancellation moves it off the gate (one compare-and-set)
     * resumes [caller], once, and lets the watch go; a later wait has an epoch of its own, so an answer or a cancellation
     * made for an earlier one touches nothing. [afresh] is what the wait has from a take of quiche's on, once [bound] passed: nothing when
     * takes do not count for its call.
     */
    class Waiting(
        val caller: Continuation<StreamRoom>,
        val wants: OutboxWants,
        val bound: Duration,
        val epoch: Int,
        private val watch: DisposableHandle,
        val afresh: Duration,
    ) : Held {
        /** The move off the gate was this wait's: [caller] takes [room], and its job is watched no more. */
        fun answered(room: StreamRoom) {
            // The watch goes before the caller runs, so a watch it makes next is never this one's successor in the job's list.
            watch.dispose()
            caller.resume(room)
        }

        /** The move off the gate was this wait's, by the caller's job: [caller] is cancelled out of it. */
        fun cancelled() {
            watch.dispose()
            caller.resumeCancelled()
        }

        /** The wait answered without parking: its job is watched no more. */
        fun unwatched() = watch.dispose()
    }

    /**
     * [sender] holds it, and the calls of [line] get it next, the first one first. A line holds the continuations of the
     * calls that wait for their turn and the [Owed] calls that do not wait.
     */
    class Lined(
        val sender: Held,
        val line: List<LineEntry>,
    ) : OutboxSender
}

/**
 * A call a caller left in the sender's line instead of waiting: the gate runs it, holding the sender, when its turn comes,
 * on the thread that gives the sender back. It must not suspend, block or throw.
 */
internal class Owed(
    private val action: () -> Unit,
) : LineEntry {
    fun run() = action()
}

/** What stands in a sender's line: a call that waits for its turn, or a call owed. */
internal sealed interface LineEntry

/** A call that waits for its turn: [caller] is resumed holding the sender. */
internal class Waiter(
    val caller: CancellableContinuation<Unit>,
) : LineEntry

/** Whether a sending call took the stream's sender, or another call holds it. */
internal enum class SenderClaim { Taken, Busy }

/**
 * A stream's one-sender gate: a sending call [claim]s it, or [awaitTurn]s it, and [release]s it on every way out; the holder
 * alone parks on it ([awaitRoom], [awaitFinTaken]) until its [SendOutbox] is [SendOutbox.ready], and the queue's call of
 * [wake] answers that wait. It holds no queue of bytes. Lock-free: one atomic state, changed by compare-and-set.
 */
@Published
internal class SenderGate(
    /** The clocks a call's wait for its turn is counted on: the connection's. */
    val clocks: Clocks,
) {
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
                        when (first) {
                            is Owed ->
                                try {
                                    first.run()
                                } finally {
                                    release()
                                }
                            is Waiter -> first.caller.resume(Unit) { _, _, _ -> release() }
                        }
                        return
                    }
                }
                is OutboxSender.Free, is OutboxSender.Held -> if (state.compareAndSet(now, OutboxSender.Free)) return
            }
        }
    }

    /**
     * Takes the sender for the caller, [SenderClaim.Taken], or leaves [owed] in the line after the calls already there and
     * answers [SenderClaim.Busy]: [owed] then runs, holding the sender, when the sender is given back to it. Never waits.
     */
    fun claimOrOwe(owed: Owed): SenderClaim {
        while (true) {
            if (claim() == SenderClaim.Taken) return SenderClaim.Taken
            val now = state.load()
            val next =
                when (now) {
                    is OutboxSender.Free -> continue
                    is OutboxSender.Held -> OutboxSender.Lined(now, listOf(owed))
                    is OutboxSender.Lined ->
                        OutboxSender.Lined(
                            now.sender,
                            now.line.filter { it !is Waiter || it.caller.isActive } + owed,
                        )
                }
            if (state.compareAndSet(now, next)) return SenderClaim.Busy
        }
    }

    /** Claims the sender after the calls in line for it; false when [policy]'s deadline passed first. Inline, so a free one costs no frame. */
    suspend inline fun awaitTurn(policy: Deadline): Boolean = claim() == SenderClaim.Taken || standInLine(policy)

    /** [awaitTurn], within the bound of a call that goes on waiting after it. */
    suspend inline fun awaitTurn(end: CallEnd): Boolean = claim() == SenderClaim.Taken || standInLine(end)

    /** [awaitTurn] of a sender that another call holds. */
    suspend fun standInLine(policy: Deadline): Boolean = standInLine(CallEnd.of(policy, clocks))

    suspend fun standInLine(end: CallEnd): Boolean {
        if (end === CallEnd.Never) {
            turn()
            return true
        }
        var held = SenderClaim.Busy
        var answered = SenderClaim.Busy
        try {
            boundedOn(end.on(clocks)) {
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
                        is OutboxSender.Held -> OutboxSender.Lined(now, listOf(Waiter(caller)))
                        is OutboxSender.Lined ->
                            OutboxSender.Lined(
                                now.sender,
                                now.line.filter { it !is Waiter || it.caller.isActive } + Waiter(caller),
                            )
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

    /**
     * Any thread: answers the sender's wait if what it waits for is in [outbox] now. A wait that holds a deadline on the
     * loop tells the loop, which lets the deadline go.
     */
    fun wake(outbox: SendOutbox) = woken(outbox, onLoop = false)

    /** [wake] from the loop, which lets the deadline of the wait it answers go before it returns. */
    fun wakeOnLoop(outbox: SendOutbox) = woken(outbox, onLoop = true)

    private fun woken(
        outbox: SendOutbox,
        onLoop: Boolean,
    ) {
        val now = now()
        if (now !is OutboxSender.Waiting) return
        when (val answer = outbox.ready(now.wants)) {
            is OutboxReadiness.Now ->
                if (unpark(now)) {
                    now.answered(answer.room)
                    if (!onLoop && now.bound.isFinite()) outbox.waitMoved()
                }
            is OutboxReadiness.NotYet -> Unit
        }
    }

    /** The loop: the bound of [waiting] passed. Answers it [StreamRoom.DeadlinePassed] unless something answered it first. */
    fun expired(waiting: OutboxSender.Waiting) {
        if (unpark(waiting)) waiting.answered(StreamRoom.DeadlinePassed)
    }

    /** Any thread: the job of [waiting]'s caller was cancelled. A wait something answered first is the caller's to take. */
    fun cancelledAt(
        outbox: SendOutbox,
        epoch: Int,
    ) {
        val waiting = now()
        if (waiting !is OutboxSender.Waiting || waiting.epoch != epoch || !unpark(waiting)) return
        waiting.cancelled()
        if (waiting.bound.isFinite()) outbox.waitMoved()
    }

    /**
     * As the sender: parks until [outbox] answers [wants], its direction is over, or [bound] passes on the loop. The
     * caller's job is watched while it waits, by a handle the wait lets go when it is answered; no cancellable
     * continuation, timeout coroutine or lambda is made per wait beyond the watch's own.
     */
    suspend fun parked(
        outbox: SendOutbox,
        wants: OutboxWants,
        bound: Duration,
        afresh: Duration,
    ): StreamRoom = suspendCoroutineUninterceptedOrReturn { raw -> park(outbox, raw.intercepted(), raw.context, wants, bound, afresh) }

    /** The answer at once when [outbox] has it by the time the wait is published, else [COROUTINE_SUSPENDED] with the wait parked. */
    @OptIn(InternalCoroutinesApi::class)
    private fun park(
        outbox: SendOutbox,
        caller: Continuation<StreamRoom>,
        context: CoroutineContext,
        wants: OutboxWants,
        bound: Duration,
        afresh: Duration,
    ): Any {
        val epoch = outbox.nextWait()
        // The watch is made before the wait is published, so it is in place whenever an answer lands.
        val watch = context[Job]?.invokeOnCompletion(onCancelling = true) { _ -> cancelledAt(outbox, epoch) } ?: NonDisposableHandle
        return published(outbox, OutboxSender.Waiting(caller, wants, bound, epoch, watch, afresh), context.isActive)
    }

    /**
     * Publishes [waiting], whose watch is in place: the answer at once when [outbox] has it by now, else
     * [COROUTINE_SUSPENDED] with the wait parked. [active] is whether its caller's job was still active when the watch was made.
     */
    internal fun published(
        outbox: SendOutbox,
        waiting: OutboxSender.Waiting,
        active: Boolean,
    ): Any {
        park(waiting)
        // The loop may have made room between the first look and the park: look again, and take the wake back if so.
        when (val now = outbox.ready(waiting.wants)) {
            is OutboxReadiness.Now -> {
                if (!unpark(waiting)) return COROUTINE_SUSPENDED
                waiting.unwatched()
                // A run of the loop may have armed its deadline meanwhile: it lets it go.
                if (waiting.bound.isFinite()) outbox.waitMoved()
                return now.room
            }
            is OutboxReadiness.NotYet -> if (waiting.bound.isFinite()) outbox.waitMoved()
        }
        // Cancelled before the wait was published: the watch found nothing to withdraw.
        if (!active) cancelledAt(outbox, waiting.epoch)
        return COROUTINE_SUSPENDED
    }
}

private fun linedOrHeld(
    sender: OutboxSender.Held,
    line: List<LineEntry>,
): OutboxSender = if (line.isEmpty()) sender else OutboxSender.Lined(sender, line)

/** As the sender: suspends until the queue has room, or its direction is over, or [policy]'s deadline passes. */
internal suspend fun SendOutbox.awaitRoom(policy: Deadline): StreamRoom = awaitFor(OutboxWants.Room, deadlineOf(policy), deadlineOf(policy))

/** [awaitRoom], within the bound of a call that waits more than once. */
internal suspend fun SendOutbox.awaitRoom(end: CallEnd): StreamRoom = awaitFor(OutboxWants.Room, end.left(gate.clocks), end.afresh())

/** [awaitFinTaken], within the bound of a call that waited before. */
internal suspend fun SendOutbox.awaitFinTaken(end: CallEnd): StreamRoom =
    awaitFor(OutboxWants.FinTaken, end.left(gate.clocks), end.afresh())

/** As the sender: suspends until quiche took our FIN, or the direction is over, or [policy]'s deadline passes. */
internal suspend fun SendOutbox.awaitFinTaken(policy: Deadline): StreamRoom =
    awaitFor(OutboxWants.FinTaken, deadlineOf(policy), deadlineOf(policy))

/** As the sender: waits on the queue's [SendOutbox.gate] for what [wants] asks, as [SendOutbox.ready] answers it. */
private suspend fun SendOutbox.awaitFor(
    wants: OutboxWants,
    bound: Duration,
    afresh: Duration,
): StreamRoom {
    when (val now = ready(wants)) {
        is OutboxReadiness.Now -> return now.room
        is OutboxReadiness.NotYet -> Unit
    }
    return gate.parked(this, wants, bound, afresh)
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
        is OutboxState.Closing -> why
        is OutboxState.Over -> why
    }

/** What a send answers for [this], with [full] the answer for want of room. */
internal inline fun Queued.answer(full: () -> NotNow.WindowFull): StreamSend =
    when (this) {
        is Queued.All -> StreamSend.Queued
        is Queued.Part -> full()
        is Queued.Ended -> why()
    }

/**
 * [block], a sending call's non-suspending try, by the call that has just claimed the sender: it gives the sender back, and
 * only then hands what [block] queued to the loop, so a reply the loop makes at once is not refused as busy for this call.
 * [settled] is asked last whether the answer still holds: the connection may have ended before the loop had the bytes.
 */
internal inline fun <R> SendOutbox.sendingNow(
    settled: (R) -> R,
    block: () -> R,
): R {
    deferHandOff()
    val answer =
        try {
            block()
        } finally {
            val owed = endDeferral()
            gate.release()
            if (owed) handOff()
        }
    return settled(answer)
}

/**
 * Asks for our FIN after the bytes of the sends before it, whoever sends now: at once when the sender is free, else it stands in
 * the sender's line like a call, without suspending or waiting, and goes when it is given the sender, after the calls ahead of it.
 */
internal fun SendOutbox.finishOwed() {
    if (gate.claim() == SenderClaim.Busy && gate.claimOrOwe(Owed { finishAsked() }) == SenderClaim.Busy) return
    try {
        finishAsked()
    } finally {
        gate.release()
    }
}
