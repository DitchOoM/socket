@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.io.Deadline
import com.ditchoom.io.within
import com.ditchoom.sansio.Clock
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.CoroutineContext

/** Where a pool's permits stand: some free and nobody waiting, or none free and callers waiting in arrival order. */
private sealed interface PermitStand {
    /** [count] permits free; nobody waits. */
    class Free(
        val count: Int,
    ) : PermitStand

    /** No permit free; [waiters], oldest first, wait for one. Never empty. */
    class Queued(
        val waiters: Array<CancellableContinuation<Unit>>,
    ) : PermitStand
}

/**
 * [size] permits, lock-free: one state word moved by compare-and-set. Taking a free permit, or giving one back with
 * nobody waiting, moves between states made once, so the fast path allocates nothing. A caller that finds none waits
 * first come, first served: a permit given back while callers wait is handed straight to the oldest, so nobody arriving
 * later takes it first. A waiter cancelled before its hand-off leaves the queue; one cancelled as a permit reaches it
 * gives that permit back.
 */
internal class Permits(
    size: Int,
) {
    private val free = Array(size + 1) { PermitStand.Free(it) }
    private val stand = AtomicReference<PermitStand>(free[size])
    private val handedBack: (Throwable, Unit, CoroutineContext) -> Unit = { _, _, _ -> release() }

    /** Takes a permit when one is free; false otherwise, and always while anyone waits. */
    fun tryAcquire(): Boolean {
        while (true) {
            val s = stand.load()
            if (s !is PermitStand.Free || s.count == 0) return false
            if (stand.compareAndSet(s, free[s.count - 1])) return true
        }
    }

    /** Takes a permit, waiting behind every earlier waiter when none is free. */
    suspend fun acquire() {
        if (tryAcquire()) return
        suspendCancellableCoroutine(::enqueue)
    }

    /**
     * As [acquire], for at most [wait] on [clock]: whether a permit is the caller's. The wait runs in a coroutine of its own, whose permit
     * may come as the time is up, which is a permit all the same, or as the caller is cancelled, who never hears of it: it goes back then.
     */
    suspend fun acquireWithin(
        wait: Deadline.Within,
        clock: Clock,
    ): Boolean {
        var held = false
        try {
            clock.within(wait, { }) {
                acquire()
                held = true
            }
        } catch (e: Throwable) {
            if (held) release()
            throw e
        }
        return held
    }

    /** Gives a permit back: to the oldest waiter, else to the free count. */
    fun release() {
        while (true) {
            when (val s = stand.load()) {
                is PermitStand.Free -> if (stand.compareAndSet(s, free[s.count + 1])) return
                is PermitStand.Queued -> {
                    val w = s.waiters
                    val next = if (w.size == 1) free[0] else PermitStand.Queued(w.copyOfRange(1, w.size))
                    if (stand.compareAndSet(s, next)) {
                        w[0].resume(Unit, handedBack)
                        return
                    }
                }
            }
        }
    }

    private fun enqueue(waiter: CancellableContinuation<Unit>) {
        while (true) {
            when (val s = stand.load()) {
                is PermitStand.Free ->
                    if (s.count > 0) {
                        // Freed since the try: taken now, nobody being ahead.
                        if (stand.compareAndSet(s, free[s.count - 1])) return waiter.resume(Unit, handedBack)
                    } else if (stand.compareAndSet(s, PermitStand.Queued(arrayOf(waiter)))) {
                        break
                    }
                is PermitStand.Queued -> if (stand.compareAndSet(s, PermitStand.Queued(s.waiters + waiter))) break
            }
        }
        // A cancel before this line runs the handler at once; one after a hand-off finds the waiter gone from the queue.
        waiter.invokeOnCancellation { leave(waiter) }
    }

    /** [waiter] was cancelled: out of the queue if still in it (a permit already handed to it comes back through [handedBack]). */
    private fun leave(waiter: CancellableContinuation<Unit>) {
        while (true) {
            val s = stand.load()
            if (s !is PermitStand.Queued) return
            val w = s.waiters
            var at = -1
            for (i in w.indices) {
                if (w[i] === waiter) {
                    at = i
                    break
                }
            }
            if (at < 0) return
            val next =
                if (w.size == 1) {
                    free[0]
                } else {
                    PermitStand.Queued(Array(w.size - 1) { if (it < at) w[it] else w[it + 1] })
                }
            if (stand.compareAndSet(s, next)) return
        }
    }

    /** Free permits now (tests). */
    fun available(): Int =
        when (val s = stand.load()) {
            is PermitStand.Free -> s.count
            is PermitStand.Queued -> 0
        }
}
