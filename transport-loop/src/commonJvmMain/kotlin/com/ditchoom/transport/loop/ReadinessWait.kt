package com.ditchoom.transport.loop

import java.util.concurrent.atomic.AtomicReference

/** How a readiness wait ended. */
@InternalSocketLoopApi
enum class Readiness {
    /** The channel may take the call it waited for: try it again. */
    Ready,

    /** The channel was closed, or its loop stopped: nothing will be ready again. */
    Closed,
}

/** Who waits on one side (incoming or write) of a channel. */
@InternalSocketLoopApi
sealed interface WaitState<out W> {
    /** Nobody waits and no interest is armed for this side. */
    data object Idle : WaitState<Nothing>

    /** [waiter] waits; this side's interest is armed on the loop or its arm task is queued. */
    class Waiting<W>(
        val waiter: W,
    ) : WaitState<W>

    /** The waiter gave up (a timeout, a cancel) with interest armed or its arm queued: the next wait reuses it. */
    data object Abandoned : WaitState<Nothing>

    /** Closed: every wait from now ends [Readiness.Closed]. */
    data object Shut : WaitState<Nothing>
}

/** What [ReadinessWait.begin] did with a waiter. */
@InternalSocketLoopApi
enum class Began {
    /** From idle: the caller must ask the loop for interest (exactly once). */
    MustArm,

    /** Interest was still armed from an abandoned wait: nothing to ask. */
    Armed,

    /** Closed: the waiter was not taken. */
    Shut,

    /** Another waiter already waits on this side: the waiter was not taken. Each side has one waiter at a time. */
    Busy,
}

/**
 * One side of a seated channel, lock-free: the caller moves it Idle → Waiting (and asks the loop for interest), the loop
 * moves it Waiting/Abandoned → Idle when the channel is ready (and drops the interest), a cancelled waiter leaves it
 * Abandoned (interest still armed, so the next wait asks for nothing), and a close shuts it. So this side's arm task is
 * queued at most once: only Idle → Waiting queues it, and only the loop, after the task ran, returns the side to Idle.
 */
@InternalSocketLoopApi
class ReadinessWait<W : Any>(
    private val wake: (W, Readiness) -> Unit,
) {
    private val state = AtomicReference<WaitState<W>>(WaitState.Idle)

    val now: WaitState<W> get() = state.get()

    /** Caller: [waiter] starts waiting, unless the side is shut or another waiter already waits. */
    fun begin(waiter: W): Began {
        val waiting = WaitState.Waiting(waiter)
        while (true) {
            when (val seen = state.get()) {
                WaitState.Idle -> if (state.compareAndSet(seen, waiting)) return Began.MustArm
                WaitState.Abandoned -> if (state.compareAndSet(seen, waiting)) return Began.Armed
                WaitState.Shut -> return Began.Shut
                is WaitState.Waiting -> return Began.Busy
            }
        }
    }

    /** Any thread: [waiter] gave up. Its interest stays armed for the next wait. */
    fun abandon(waiter: W) {
        val seen = state.get()
        if (seen is WaitState.Waiting && seen.waiter === waiter) state.compareAndSet(seen, WaitState.Abandoned)
    }

    /** Loop: the channel is ready for this side. The side is idle afterwards, and its interest must be dropped. */
    fun ready() {
        while (true) {
            when (val seen = state.get()) {
                is WaitState.Waiting ->
                    if (state.compareAndSet(seen, WaitState.Idle)) {
                        wake(seen.waiter, Readiness.Ready)
                        return
                    }
                WaitState.Abandoned -> if (state.compareAndSet(seen, WaitState.Idle)) return
                WaitState.Idle, WaitState.Shut -> return
            }
        }
    }

    /** Any thread, idempotent: every wait, now and later, ends [Readiness.Closed]. */
    fun shut() {
        val seen = state.getAndSet(WaitState.Shut)
        if (seen is WaitState.Waiting) wake(seen.waiter, Readiness.Closed)
    }
}
