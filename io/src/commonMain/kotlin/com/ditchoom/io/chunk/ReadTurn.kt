package com.ditchoom.io.chunk

import com.ditchoom.io.OurSide
import com.ditchoom.io.ReadInProgress
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** The turn to read a link, and with it the link's [held] bytes: one read's at a time, and the closer's once no read has it. */
@OptIn(ExperimentalAtomicApi::class)
internal class ReadTurn(
    private val held: HeldChunk,
) {
    /**
     * Who has the link's bytes. [Keeping] is [Free] with bytes held; a close while a read has its turn waits for it ([Ending]).
     * [Looking] is a half-close's one non-waiting look at the link: it has the turn for as long as one non-blocking read takes, and
     * a read that starts meanwhile waits for it to end (see [start]) instead of failing.
     */
    enum class State { Free, Keeping, Reading, Looking, Ending, Closed }

    private val state = AtomicReference(State.Free)

    val now: State get() = state.load()

    /** Whether this side closed the link. */
    val ourSide: OurSide
        get() =
            when (state.load()) {
                State.Free, State.Keeping, State.Reading, State.Looking -> OurSide.Open
                State.Ending, State.Closed -> OurSide.Closed
            }

    /** Takes the turn: false once the link closed. */
    fun start(): Boolean {
        while (true) {
            when (val now = state.load()) {
                State.Free, State.Keeping -> if (state.compareAndSet(now, State.Reading)) return true
                State.Reading -> throw ReadInProgress()
                // A look takes one non-blocking read and gives the turn back: waiting for it is bounded, and no reader sees it.
                State.Looking -> Unit
                // A close came while a read had the turn, and that read may be the caller itself.
                State.Ending, State.Closed -> return false
            }
        }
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
        if (state.compareAndSet(State.Reading, after) || state.compareAndSet(State.Looking, after)) return
        // Closed meanwhile.
        held.drop()
        state.store(State.Closed)
    }

    /** The link is another's now: turns again. Only from [State.Closed]. */
    fun renew() {
        state.compareAndSet(State.Closed, State.Free).let { }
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
