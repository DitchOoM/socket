package com.ditchoom.socket.loop

import kotlin.concurrent.atomics.AtomicInt

/**
 * Who may use a descriptor, so its number is freed once and never under a call that names it: a user is let in while the
 * gate is open, and closing lets nobody in. Whoever leaves the closed gate empty, the closer included, frees the
 * descriptor: exactly one party does, because nobody enters a closed gate.
 */
@InternalSocketLoopApi
class DescriptorGate {
    /** Bit 0: closed. The rest: parties inside. */
    private val state = AtomicInt(0)

    val isOpen: Boolean get() = state.load() and CLOSED == 0

    /** Lets the caller in, who then leaves with [leave]; false once the gate closed. */
    fun enter(): Boolean {
        while (true) {
            val now = state.load()
            if (now and CLOSED != 0) return false
            if (state.compareAndSet(now, now + PARTY)) return true
        }
    }

    /** True when the caller left a closed gate empty: it frees the descriptor. */
    fun leave(): Boolean {
        while (true) {
            val now = state.load()
            if (state.compareAndSet(now, now - PARTY)) return now == PARTY + CLOSED
        }
    }

    /** Closes the gate. True when nobody was inside: the caller frees the descriptor. A second close answers false. */
    fun close(): Boolean {
        while (true) {
            val now = state.load()
            if (now and CLOSED != 0) return false
            if (state.compareAndSet(now, now or CLOSED)) return now == 0
        }
    }

    private companion object {
        const val CLOSED = 1
        const val PARTY = 2
    }
}
