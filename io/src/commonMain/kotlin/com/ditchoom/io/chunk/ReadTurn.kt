package com.ditchoom.io.chunk

import com.ditchoom.io.OurSide
import com.ditchoom.io.ReadInProgress
import kotlinx.coroutines.CompletableDeferred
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

    /** A look has the turn and a read waits for its end: [gate] is what the look's [finish] completes. In the state itself, so that a read and a look agree by one compare-and-set, and a link that never looks pays nothing for it. */
    private class LookMarked(
        val gate: CompletableDeferred<Unit>,
    )

    // A [State], or [LookMarked] (a [State.Looking] with a read waiting for its end).
    private val state = AtomicReference<Any>(State.Free)

    /** What the read that was answered [Start.Marked] waits on. Only that read reads it. */
    var gate: CompletableDeferred<Unit> = NoLookToWaitFor
        private set

    val now: State
        get() =
            when (val now = state.load()) {
                is LookMarked -> State.Looking
                else -> now as State
            }

    /** Whether this side closed the link. */
    val ourSide: OurSide
        get() =
            when (val now = state.load()) {
                State.Ending, State.Closed -> OurSide.Closed
                else -> OurSide.Open
            }

    /** Takes the turn, or says why not: the link closed, or a look has it and this read is marked for its end. */
    fun start(): Start {
        while (true) {
            when (val now = state.load()) {
                State.Free, State.Keeping -> if (state.compareAndSet(now, State.Reading)) return Start.Took
                State.Reading -> throw ReadInProgress()
                // A look takes one non-blocking read and gives the turn back: the read is woken by that, and starts again.
                State.Looking -> {
                    val mine = CompletableDeferred<Unit>()
                    if (state.compareAndSet(now, LookMarked(mine))) {
                        gate = mine
                        return Start.Marked
                    }
                }
                // Two reads at once is the caller's mistake, as it is without a look.
                is LookMarked -> throw ReadInProgress()
                // A close came while a read had the turn, and that read may be the caller itself.
                else -> return Start.Closed
            }
        }
    }

    /** The read that waited on [gate] stops waiting (it was cancelled): the look is a look again. */
    fun unmark() {
        val mine = gate
        gate = NoLookToWaitFor
        val now = state.load()
        if (now is LookMarked && now.gate === mine) state.compareAndSet(now, State.Looking).let { }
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
                else -> return false
            }
        }
    }

    /** Gives the turn back, after a read or a look: a read that waits for the look is woken, and starts again. */
    fun finish() {
        val before = held.reader
        held.dropIfLeft()
        giveTurn()
        // A reader that left after the look above found the turn taken, and leaves it to this read: taken once more, for that.
        if (before == HeldChunk.Reader.Here && held.reader == HeldChunk.Reader.Left && startLook()) finish()
    }

    private fun giveTurn() {
        val after = if (held.remaining > 0) State.Keeping else State.Free
        while (true) {
            when (val now = state.load()) {
                State.Reading, State.Looking -> if (state.compareAndSet(now, after)) return
                is LookMarked ->
                    if (state.compareAndSet(now, after)) {
                        now.gate.complete(Unit)
                        return
                    }
                else -> {
                    // Closed meanwhile.
                    held.dropIfLeft()
                    held.drop()
                    state.store(State.Closed)
                    return
                }
            }
        }
    }

    /**
     * The reader will not read on: what is held goes back now, or at the end of the read that has the turn. Unlike a [close] the link's end
     * stays what it was, so whoever asks how it ended is still told.
     */
    fun leave() {
        held.reader = HeldChunk.Reader.Left
        if (startLook()) finish()
    }

    /**
     * Whether nobody has the turn, and nobody gets it from now until [renew]: the first half of giving the link to another reader. False
     * changes nothing: a read that still has the turn goes on seeing that its reader left.
     */
    fun rests(): Boolean = state.compareAndSet(State.Closed, State.Ending) || state.compareAndSet(State.Free, State.Ending)

    /**
     * Turns again, for another reader: the second half, by whoever [rests] answered true. The reader is written before the turn is free, so
     * no late [finish] finds a free turn whose reader is gone.
     */
    fun renew() {
        held.reader = HeldChunk.Reader.Here
        state.store(State.Free)
    }

    /** This side closed the link: no more turns, and what is held goes back once no read has it. */
    fun close() {
        while (true) {
            when (val now = state.load()) {
                State.Free -> {
                    // Nothing is held, but the source may have something in hand for a reader that left.
                    val next = if (held.reader == HeldChunk.Reader.Left) State.Ending else State.Closed
                    if (state.compareAndSet(now, next)) {
                        if (next == State.Ending) {
                            held.dropIfLeft()
                            state.store(State.Closed)
                        }
                        return
                    }
                }
                State.Reading, State.Looking -> if (state.compareAndSet(now, State.Ending)) return
                // The read that waits for the look is woken: it starts again and finds the link closed.
                is LookMarked ->
                    if (state.compareAndSet(now, State.Ending)) {
                        now.gate.complete(Unit)
                        return
                    }
                State.Keeping ->
                    if (state.compareAndSet(now, State.Ending)) {
                        held.dropIfLeft()
                        held.drop()
                        state.store(State.Closed)
                        return
                    }
                else -> return
            }
        }
    }
}
