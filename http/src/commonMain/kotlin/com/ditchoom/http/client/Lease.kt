package com.ditchoom.http.client

import kotlin.concurrent.atomics.AtomicInt

/** The connection lent to a call for one attempt: which, under what lease, and whether it had carried requests before. */
internal class Lease {
    /** [Slot.Vacant] between calls. */
    var on: Slot = Slot.Vacant
        private set
    var token = 0L
        private set
    private var idleNanos = Pool.FRESH

    /** Whether it answered a call before this one: the server may have closed it for being idle. */
    val isReused: Boolean get() = idleNanos != Pool.FRESH

    fun given(
        on: Carrier,
        token: Long,
        idleFor: Long,
    ) {
        this.on = on
        this.token = token
        idleNanos = idleFor
    }

    fun over() {
        on = Slot.Vacant
    }
}

/**
 * Whose an exchange is, in one word: nobody's (pooled), a call's, a call's with a run of it under way; and whether that call left an
 * attempt whose lane may still read it, which keeps the exchange out of the pool for good.
 */
internal class CallLife {
    private val word = AtomicInt(FREE)

    /** Takes a pooled exchange for a call. */
    fun claim(): Boolean = word.compareAndSet(FREE, CLAIMED)

    /** Begins a run; false while another is under way. */
    fun beginRun(): Boolean {
        while (true) {
            val w = word.load()
            if (w and RUNNING != 0) return false
            if (word.compareAndSet(w, w or RUNNING)) return true
        }
    }

    fun endRun() = change { it and RUNNING.inv() }

    /** The call left an attempt. */
    fun leave() = change { it or LEFT }

    val hasLeft: Boolean get() = word.load() and LEFT != 0
    val isRunning: Boolean get() = word.load() and RUNNING != 0

    /** Whether the call is over with it and it may be pooled: no run under way, no attempt left. */
    val isOver: Boolean get() = word.load() == CLAIMED

    /** Pooled again. Only when [isOver], and last: another call may have it from here. */
    fun free() = word.store(FREE)

    private inline fun change(next: (Int) -> Int) {
        while (true) {
            val w = word.load()
            if (word.compareAndSet(w, next(w))) return
        }
    }

    private companion object {
        const val FREE = 0
        const val CLAIMED = 1
        const val RUNNING = 2
        const val LEFT = 4
    }
}
