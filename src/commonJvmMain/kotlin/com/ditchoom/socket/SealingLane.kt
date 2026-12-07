package com.ditchoom.socket

import com.ditchoom.buffer.BaseJvmBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.Queue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/** What one turn on a [SealingLane] seals. */
internal enum class Sealing { Write, Handshake, CloseNotify }

/** Seals [Sealing] work into records and sends them; called by whichever caller holds the lane. */
internal fun interface RecordSealer {
    /** The plaintext bytes consumed. */
    suspend fun seal(
        sealing: Sealing,
        plainText: BaseJvmBuffer,
        timeout: Duration,
    ): Int
}

/**
 * One lane through which records are sealed and sent, so they reach the wire in the order the engine numbered them.
 * Writers never wait on a lock. A writer that finds the lane idle takes it with one CAS and seals its own bytes in
 * place ([tryHold], nothing allocated); a writer that finds it held queues a [Turn] and suspends, and the holder seals
 * and sends the queued turns in order before letting the lane go ([serve]).
 *
 * The holder lets go by setting the lane idle and then looking at the queue again ([releaseOrKeep]). A writer queues
 * its turn and then tries the CAS again ([queued]). Both are sequentially consistent, so one of the two sees the
 * other: the holder sees the turn and takes the lane back, or the writer sees the lane idle and takes it. A turn is
 * never left queued with nobody holding the lane.
 *
 * A queued writer cancelled before the holder took its turn withdraws it ([Turn.cancel]): nothing was sealed, so there
 * is no hole in the record sequence and nothing is sent for it. Once taken, the turn is sealed and sent whole (a torn
 * record ends the connection); its writer waits for that without cancellation, since its buffer is being read, and
 * then reports the cancellation. A holder that is cancelled, fails, or has served [BATCH] turns hands the lane to the
 * next queued writer, which seals its own and serves on ([passOn]).
 */
internal class SealingLane(
    private val sealer: RecordSealer,
    private val queue: Queue<Turn> = ConcurrentLinkedQueue(),
) {
    private val state = AtomicReference(LaneState.Idle)

    /** Takes the lane if it is idle. The caller then seals its own and calls [finishTurn]. */
    fun tryHold(): Boolean = state.compareAndSet(LaneState.Idle, LaneState.Held)

    /** After the holder's own turn: true when queued turns are its to [serve]; false when the lane was let go. */
    fun finishTurn(): Boolean = queue.peek() != null || releaseOrKeep()

    /** Seals one piece of work in order: in place when the lane is idle, else as a queued [Turn]. */
    suspend fun submit(
        sealing: Sealing,
        plainText: BaseJvmBuffer,
        timeout: Duration,
    ): Int {
        if (!tryHold()) return queued(sealing, plainText, timeout)
        return holderTurn(sealing, plainText, timeout)
    }

    /** Queues a turn for the holder, or takes the lane if it was let go meanwhile, and waits for the turn's outcome. */
    suspend fun queued(
        sealing: Sealing,
        plainText: BaseJvmBuffer,
        timeout: Duration,
    ): Int {
        val turn = Turn(sealing, plainText, timeout)
        queue.offer(turn)
        if (tryHold()) serve()
        val outcome =
            try {
                turn.outcome.await()
            } catch (e: CancellationException) {
                abandon(turn)
                throw e
            }
        return when (outcome) {
            is Outcome.Sealed -> outcome.consumed
            is Outcome.Failed -> throw outcome.cause
            Outcome.HandedOver -> holderTurn(sealing, plainText, timeout)
        }
    }

    /** The holder's own turn, then the queue's. */
    private suspend fun holderTurn(
        sealing: Sealing,
        plainText: BaseJvmBuffer,
        timeout: Duration,
    ): Int {
        val consumed =
            try {
                sealer.seal(sealing, plainText, timeout)
            } catch (e: Throwable) {
                passOn(null)
                throw e
            }
        if (finishTurn()) serve()
        return consumed
    }

    /** Seals and sends the queued turns in order, as the holder, until the queue is empty and the lane let go. */
    suspend fun serve() {
        var served = 0
        while (true) {
            val turn = queue.poll()
            if (turn == null) {
                if (releaseOrKeep()) continue
                return
            }
            if (served == BATCH || !currentCoroutineContext().isActive) {
                passOn(turn)
                return
            }
            if (!turn.take()) continue // withdrawn by its cancelled writer: never sealed, never sent
            served++
            val outcome =
                try {
                    // A sealed record goes out whole even if this holder is cancelled meanwhile: a torn one ends the stream.
                    Outcome.Sealed(withContext(NonCancellable) { sealer.seal(turn.sealing, turn.plainText, turn.timeout) })
                } catch (e: Throwable) {
                    Outcome.Failed(e)
                }
            turn.outcome.complete(outcome)
        }
    }

    /**
     * Gives the lane to the first queued writer still waiting ([first], else the queue's head), which seals its own and
     * serves on; lets it go when nobody waits. Never suspends, so a cancelled or failed holder can always call it.
     */
    fun passOn(first: Turn?) {
        var turn = first ?: queue.poll()
        while (true) {
            if (turn == null) {
                if (!releaseOrKeep()) return
                turn = queue.poll()
                continue
            }
            if (turn.handOver()) return
            turn = queue.poll()
        }
    }

    /** Lets the lane go, then looks again: true when a turn was queued meanwhile and this holder took the lane back. */
    private fun releaseOrKeep(): Boolean {
        state.set(LaneState.Idle)
        return queue.peek() != null && tryHold()
    }

    /** A cancelled writer's turn: withdrawn if still queued; else waited for, or the handed-over lane passed on. */
    private suspend fun abandon(turn: Turn) {
        if (turn.cancel()) return
        val outcome = withContext(NonCancellable) { turn.outcome.await() }
        if (outcome === Outcome.HandedOver) passOn(null)
    }

    internal class Turn(
        val sealing: Sealing,
        val plainText: BaseJvmBuffer,
        val timeout: Duration,
    ) {
        private val state = AtomicReference(TurnState.Queued)
        val outcome = CompletableDeferred<Outcome>()

        /** The holder takes it to seal: false when its writer withdrew it first. */
        fun take(): Boolean = state.compareAndSet(TurnState.Queued, TurnState.Taken)

        /** Its writer withdraws it: false when the holder took it or handed it the lane first. */
        fun cancel(): Boolean = state.compareAndSet(TurnState.Queued, TurnState.Withdrawn)

        /** The holder gives its writer the lane: false when the writer withdrew it first. */
        fun handOver(): Boolean {
            if (!state.compareAndSet(TurnState.Queued, TurnState.HandedOver)) return false
            outcome.complete(Outcome.HandedOver)
            return true
        }
    }

    internal sealed interface Outcome {
        class Sealed(
            val consumed: Int,
        ) : Outcome

        class Failed(
            val cause: Throwable,
        ) : Outcome

        data object HandedOver : Outcome
    }

    private enum class LaneState { Idle, Held }

    private enum class TurnState { Queued, Taken, Withdrawn, HandedOver }

    private companion object {
        /** The most queued turns one holder serves before handing the lane on, so no writer serves the others forever. */
        const val BATCH = 64
    }
}
