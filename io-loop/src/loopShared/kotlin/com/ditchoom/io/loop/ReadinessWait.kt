package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import kotlin.concurrent.atomics.AtomicReference

/** How a readiness wait ended. */
@InternalIoApi
enum class Readiness {
    /** The channel may take the call it waited for: try it again. */
    Ready,

    /** The system did not watch the channel, for now or for ever: the next wait asks it again, so a caller pauses before it waits again. */
    Refused,

    /** The channel was closed, or its loop stopped: nothing will be ready again. */
    Closed,
}

/** Who waits on one side (incoming or write) of a channel. */
internal sealed interface WaitState<out W> {
    /** Nobody waits and no interest is armed for this side. */
    data object Idle : WaitState<Nothing>

    /** [waiter] waits; this side's interest is armed on the loop or its arm task is queued. */
    class Waiting<W>(
        val waiter: W,
    ) : WaitState<W>

    /** Nobody waits and interest is armed or its arm queued (a waiter gave up, or was told of an arrival): the next wait reuses it. */
    data object Armed : WaitState<Nothing>

    /** Closed: every wait from now ends [Readiness.Closed]. */
    data object Shut : WaitState<Nothing>
}

/** What becomes of a side's interest after an arrival. */
internal enum class Interest { Stays, Drop }

/** What [ReadinessWait.begin] did with a waiter. */
@InternalIoApi
enum class Began {
    /** From idle: the caller must ask the loop for interest (exactly once). */
    MustArm,

    /** Interest was still armed from the wait before: nothing to ask. */
    Armed,

    /** Closed: the waiter was not taken. */
    Shut,

    /** Another waiter already waits on this side: the waiter was not taken. Each side has one waiter at a time. */
    Busy,
}

/**
 * One side of a seated channel, lock-free: the caller moves it Idle → Waiting (and asks the loop for interest), the loop
 * moves it Waiting/Armed → Idle when the channel is ready (and drops the interest), a cancelled waiter leaves it Armed
 * (interest still armed, so the next wait asks for nothing), and a close shuts it. A channel that is reported once for what
 * arrives ([Reports.OnArrival]) stays Armed after a waiter was told, and turns Idle at an arrival nobody waits for. So this side's
 * arm task is queued at most once: only Idle → Waiting queues it, and only the loop, after the task ran, returns the side to Idle.
 */
internal class ReadinessWait<W : Any>(
    private val wake: (W, Readiness) -> Unit,
) {
    private val state = AtomicReference<WaitState<W>>(WaitState.Idle)

    val now: WaitState<W> get() = state.load()

    /** Caller: [waiter] starts waiting, unless the side is shut or another waiter already waits. */
    fun begin(waiter: W): Began {
        val waiting = WaitState.Waiting(waiter)
        while (true) {
            when (val seen = state.load()) {
                WaitState.Idle -> if (state.compareAndSet(seen, waiting)) return Began.MustArm
                WaitState.Armed -> if (state.compareAndSet(seen, waiting)) return Began.Armed
                WaitState.Shut -> return Began.Shut
                is WaitState.Waiting -> return Began.Busy
            }
        }
    }

    /** Any thread: [waiter] gave up. Its interest stays armed for the next wait. */
    fun abandon(waiter: W) {
        val seen = state.load()
        if (seen is WaitState.Waiting && seen.waiter === waiter) state.compareAndSet(seen, WaitState.Armed).let { }
    }

    /** Loop: the channel is ready for this side. The side is idle afterwards, and its interest must be dropped. */
    fun ready() {
        while (true) {
            when (val seen = state.load()) {
                is WaitState.Waiting ->
                    if (state.compareAndSet(seen, WaitState.Idle)) {
                        wake(seen.waiter, Readiness.Ready)
                        return
                    }
                WaitState.Armed -> if (state.compareAndSet(seen, WaitState.Idle)) return
                WaitState.Idle, WaitState.Shut -> return
            }
        }
    }

    /**
     * Loop: something arrived on a channel that is reported once for it. A waiter is told and the interest stays for its next wait; with nobody
     * waiting it must be dropped, or every datagram would wake the loop for nothing.
     */
    fun arrived(): Interest {
        while (true) {
            when (val seen = state.load()) {
                is WaitState.Waiting ->
                    if (state.compareAndSet(seen, WaitState.Armed)) {
                        wake(seen.waiter, Readiness.Ready)
                        return Interest.Stays
                    }
                WaitState.Armed -> if (state.compareAndSet(seen, WaitState.Idle)) return Interest.Drop
                WaitState.Idle, WaitState.Shut -> return Interest.Drop
            }
        }
    }

    /** Loop: the system does not watch the channel. Nothing is armed any more, and the next wait asks again. */
    fun refused() {
        while (true) {
            when (val seen = state.load()) {
                is WaitState.Waiting ->
                    if (state.compareAndSet(seen, WaitState.Idle)) {
                        wake(seen.waiter, Readiness.Refused)
                        return
                    }
                WaitState.Armed -> if (state.compareAndSet(seen, WaitState.Idle)) return
                WaitState.Idle, WaitState.Shut -> return
            }
        }
    }

    /** Any thread, idempotent: every wait, now and later, ends [Readiness.Closed]. */
    fun shut() {
        val seen = state.exchange(WaitState.Shut)
        if (seen is WaitState.Waiting) wake(seen.waiter, Readiness.Closed)
    }
}
