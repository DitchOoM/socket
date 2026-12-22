package com.ditchoom.io.chunk

import com.ditchoom.io.OurSide
import com.ditchoom.io.ReadInProgress
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What a read that starts during a look waits on when no one does: finished, shared, never completed again. */
internal val NoLookToWaitFor: CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { it.complete(Unit) }

/** The turn to read a link, and with it the link's [held] bytes: one read's at a time, and the closer's once no read has it. */
@OptIn(ExperimentalAtomicApi::class)
internal class ReadTurn(
    private val held: HeldChunk,
) {
    /**
     * Who has the link's bytes. [Keeping] is [Free] with bytes held; a close while a read has its turn waits for it ([Ending]).
     * [Looking] is a half-close's one non-waiting look at the link: it has the turn for as long as one non-blocking read takes, and
     * a read that starts meanwhile leaves a mark and waits for it to end (see [start]) instead of failing.
     */
    enum class State { Free, Keeping, Reading, Looking, Ending, Closed }

    /** What [start] answers. */
    enum class Start {
        /** The read has the turn. */
        Took,

        /** The link closed: no more turns. */
        Closed,

        /** A look has the turn: the read left a mark ([gate]) that the look's end completes, and starts again then. */
        Marked,
    }

    private val state = AtomicReference(State.Free)

    // The mark of the one read that waits for a look to end; [NoLookToWaitFor] when none does. A plain volatile field: an atomic here
    // would be a second object in every link's read turn, for a wait that only a half-close's look ever causes.
    @Volatile
    private var mark: CompletableDeferred<Unit> = NoLookToWaitFor

    /** What the read that was answered [Start.Marked] waits on. Only that read reads it. */
    var gate: CompletableDeferred<Unit> = NoLookToWaitFor
        private set

    val now: State get() = state.load()

    /** Whether this side closed the link. */
    val ourSide: OurSide
        get() =
            when (state.load()) {
                State.Free, State.Keeping, State.Reading, State.Looking -> OurSide.Open
                State.Ending, State.Closed -> OurSide.Closed
            }

    /** Takes the turn, or says why not: the link closed, or a look has it and this read is marked for its end. */
    fun start(): Start {
        while (true) {
            when (val now = state.load()) {
                State.Free, State.Keeping -> if (state.compareAndSet(now, State.Reading)) return Start.Took
                State.Reading -> throw ReadInProgress()
                // A look takes one non-blocking read and gives the turn back: the read is woken by that, and starts again.
                State.Looking -> if (leaveMark()) return Start.Marked
                // A close came while a read had the turn, and that read may be the caller itself.
                State.Ending, State.Closed -> return Start.Closed
            }
        }
    }

    /** False when the look ended meanwhile: the read starts again. */
    private fun leaveMark(): Boolean {
        val mine = CompletableDeferred<Unit>()
        // Two reads at once is the caller's mistake, as it is without a look.
        if (mark !== NoLookToWaitFor) throw ReadInProgress()
        mark = mine
        // The mark is written before the state is read here, and the state before the mark in [finish]: one of them sees the other.
        if (state.load() === State.Looking) {
            gate = mine
            return true
        }
        if (mark === mine) mark = NoLookToWaitFor
        return false
    }

    /** The read that waited on [gate] stops waiting (it was cancelled). */
    fun unmark() {
        if (mark === gate) mark = NoLookToWaitFor
        gate = NoLookToWaitFor
    }

    /** The read that waited on [gate] starts again. */
    fun marked() {
        gate = NoLookToWaitFor
    }

    /**
     * Takes the turn for a look at the link: false when a read has it (that read will see what a look would), or the link closed.
     * Only a [finish] gives it back.
     */
    fun startLook(): Boolean {
        while (true) {
            when (val now = state.load()) {
                State.Free, State.Keeping -> if (state.compareAndSet(now, State.Looking)) return true
                State.Reading, State.Looking, State.Ending, State.Closed -> return false
            }
        }
    }

    /** Gives the turn back, after a read or a look. */
    fun finish() {
        val after = if (held.remaining > 0) State.Keeping else State.Free
        if (!(state.compareAndSet(State.Reading, after) || state.compareAndSet(State.Looking, after))) {
            // Closed meanwhile.
            held.drop()
            state.store(State.Closed)
        }
        // After the state, so that a read that marked itself and saw the look still there is seen here.
        val waiting = mark
        if (waiting !== NoLookToWaitFor) {
            mark = NoLookToWaitFor
            waiting.complete(Unit)
        }
    }

    /** This side closed the link: no more turns, and what is held goes back once no read has it. */
    fun close() {
        while (true) {
            when (val now = state.load()) {
                State.Free -> if (state.compareAndSet(now, State.Closed)) return
                State.Reading, State.Looking -> if (state.compareAndSet(now, State.Ending)) return
                State.Keeping ->
                    if (state.compareAndSet(now, State.Ending)) {
                        held.drop()
                        state.store(State.Closed)
                        return
                    }
                State.Ending, State.Closed -> return
            }
        }
    }
}
