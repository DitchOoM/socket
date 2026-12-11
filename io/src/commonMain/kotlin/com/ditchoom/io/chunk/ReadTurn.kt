package com.ditchoom.io.chunk

import com.ditchoom.io.InternalIoApi

import com.ditchoom.io.OurSide
import com.ditchoom.io.ReadInProgress
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** The turn to read a link, and with it the link's [held] bytes: one read's at a time, and the closer's once no read has it. */
@OptIn(ExperimentalAtomicApi::class)
@InternalIoApi class ReadTurn(
    private val held: HeldChunk,
) {
    /** Who has the link's bytes. [Keeping] is [Free] with bytes held; a close while a read has its turn waits for it ([Ending]). */
    enum class State { Free, Keeping, Reading, Ending, Closed }

    private val state = AtomicReference(State.Free)

    val now: State get() = state.load()

    /** Whether this side closed the link. */
    val ourSide: OurSide
        get() =
            when (state.load()) {
                State.Free, State.Keeping, State.Reading -> OurSide.Open
                State.Ending, State.Closed -> OurSide.Closed
            }

    /** Takes the turn: false once the link closed. */
    fun start(): Boolean {
        while (true) {
            when (val now = state.load()) {
                State.Free, State.Keeping -> if (state.compareAndSet(now, State.Reading)) return true
                State.Reading -> throw ReadInProgress()
                // A close came while a read had the turn, and that read may be the caller itself.
                State.Ending, State.Closed -> return false
            }
        }
    }

    /** Gives the turn back. */
    fun finish() {
        val after = if (held.remaining > 0) State.Keeping else State.Free
        if (state.compareAndSet(State.Reading, after)) return
        // Closed meanwhile.
        held.drop()
        state.store(State.Closed)
    }

    /** This side closed the link: no more turns, and what is held goes back once no read has it. */
    fun close() {
        while (true) {
            when (val now = state.load()) {
                State.Free -> if (state.compareAndSet(now, State.Closed)) return
                State.Reading -> if (state.compareAndSet(now, State.Ending)) return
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
