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
 * attempt whose lane may still read it, which keeps the exchange out of the pool for good. A call that ends while a run goes on leaves the
 * exchange to that run: the last of the two gives it back, once.
 */
internal class CallLife {
    private val word = AtomicInt(FREE)

    /** Takes a pooled exchange for a call. */
    fun claim(): Boolean = word.compareAndSet(FREE, CLAIMED)

    /** Begins a run; false while another is under way, or once the call is over. */
    fun beginRun(): Boolean {
        while (true) {
            val w = word.load()
            if (w and (CLAIMED or RUNNING or ENDED) != CLAIMED) return false
            if (word.compareAndSet(w, w or RUNNING)) return true
        }
    }

    /** The run is over: whether the call ended before it, so that the exchange is this run's to give back. */
    fun endRun(): Boolean = change { it and RUNNING.inv() } and ENDED != 0

    /**
     * The call is over: whether the exchange is its to give back now. True once: not when it is over already, and not while a run is under
     * way, which gives it back as it ends.
     */
    fun endCall(): Boolean =
        change {
            when {
                it and CLAIMED == 0 -> it
                it and RUNNING != 0 -> it or ENDED or OUTLIVED
                else -> it or ENDED
            }
        } and (CLAIMED or RUNNING or ENDED) == CLAIMED

    /** The call left an attempt. */
    fun leave() = change { it or LEFT }.let { }

    val hasLeft: Boolean get() = word.load() and LEFT != 0

    /** Whether the call is over with it and it may be pooled: no run under way, none that outlived the call, no attempt left. */
    val isOver: Boolean get() = word.load() and (CLAIMED or RUNNING or OUTLIVED or LEFT) == CLAIMED

    /** Pooled again. Only when [isOver], and last: another call may have it from here. */
    fun free() = word.store(FREE)

    /** Answers the word as it was. */
    private inline fun change(next: (Int) -> Int): Int {
        while (true) {
            val w = word.load()
            if (word.compareAndSet(w, next(w))) return w
        }
    }

    private companion object {
        const val FREE = 0
        const val CLAIMED = 1
        const val RUNNING = 2
        const val LEFT = 4
        const val ENDED = 8

        /** A run was under way when the call ended. */
        const val OUTLIVED = 16
    }
}
