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

    /**
     * No permit free; callers wait for one. A queue in two lists that never change: [first] is the oldest, and [last] the newest, back to the one
     * after the last of [first]. So a caller that comes makes one link, whoever waits. [gone] is about how many of the [size] left meanwhile.
     */
    class Queued(
        val first: Links,
        val last: Links,
        val size: Int,
        val gone: Int,
    ) : PermitStand
}

/** Callers one behind the other; a list never changes. */
private sealed interface Links {
    object End : Links
}

private class Link(
    val waiter: Waiter,
    val next: Links,
) : Links

/** One caller waiting for a permit. It is handed one or it leaves, whichever is first. */
private class Waiter(
    private val caller: CancellableContinuation<Unit>,
) {
    private val waits = AtomicReference(true)

    val isHere: Boolean get() = waits.load()

    /** Whether this ended the wait. */
    fun over(): Boolean = waits.compareAndSet(true, false)

    fun resume(onCancellation: (Throwable, Unit, CoroutineContext) -> Unit) = caller.resume(Unit, onCancellation)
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
                    val served = s.oldestHere()
                    when (served) {
                        Links.End -> if (stand.compareAndSet(s, free[1])) return
                        // One that left as it was served leaves the permit here, for the next.
                        is Link ->
                            if (stand.compareAndSet(s, s.after(served)) && served.waiter.over()) return served.waiter.resume(handedBack)
                    }
                }
            }
        }
    }

    private fun PermitStand.Queued.oldestHere(): Links =
        when (val older = firstHere(first)) {
            is Link -> older
            Links.End -> firstHere(reversed(last))
        }

    private fun firstHere(from: Links): Links {
        var link = from
        while (link is Link && !link.waiter.isHere) link = link.next
        return link
    }

    /** This queue without [served] and those before it. */
    private fun PermitStand.Queued.after(served: Link): PermitStand {
        var before = 0
        var link = first
        while (link is Link && link !== served) {
            before++
            link = link.next
        }
        // Served out of the newer list: it is turned round, once for each caller in it, and is the older one from here.
        val rest = served.next
        val newer = if (link === served) last else Links.End
        if (link !== served) before = size - 1 - lengthOf(rest)
        if (rest === Links.End && newer === Links.End) return free[0]
        return PermitStand.Queued(rest, newer, size - before - 1, (gone - before).coerceAtLeast(0))
    }

    private fun enqueue(caller: CancellableContinuation<Unit>) {
        val waiter = Waiter(caller)
        while (true) {
            when (val s = stand.load()) {
                is PermitStand.Free ->
                    if (s.count > 0) {
                        // Freed since the try: taken now, nobody being ahead.
                        if (stand.compareAndSet(s, free[s.count - 1])) return caller.resume(Unit, handedBack)
                    } else if (stand.compareAndSet(s, PermitStand.Queued(Links.End, Link(waiter, Links.End), 1, 0))) {
                        break
                    }
                is PermitStand.Queued ->
                    if (stand.compareAndSet(s, PermitStand.Queued(s.first, Link(waiter, s.last), s.size + 1, s.gone))) break
            }
        }
        // A cancel before this line runs the handler at once.
        caller.invokeOnCancellation { leave(waiter) }
    }

    /**
     * [waiter] was cancelled: nobody hands it a permit from here (one already handed to it comes back through [handedBack]). Its link stays
     * until half of the queue are such, then they go together: a leaving costs what a coming does, and a queue holds no more of them than of
     * callers that wait.
     */
    private fun leave(waiter: Waiter) {
        if (!waiter.over()) return
        while (true) {
            val s = stand.load()
            if (s !is PermitStand.Queued) return
            val gone = s.gone + 1
            val next = if (gone * 2 > s.size) s.ofThoseHere() else PermitStand.Queued(s.first, s.last, s.size, gone)
            if (stand.compareAndSet(s, next)) return
        }
    }

    private fun PermitStand.Queued.ofThoseHere(): PermitStand {
        var kept: Links = Links.End
        var count = 0

        fun keep(from: Links) {
            var link = from
            while (link is Link) {
                if (link.waiter.isHere) {
                    kept = Link(link.waiter, kept)
                    count++
                }
                link = link.next
            }
        }
        keep(first)
        keep(reversed(last))
        return if (count == 0) free[0] else PermitStand.Queued(Links.End, kept, count, 0)
    }

    private fun reversed(from: Links): Links {
        var link = from
        var turned: Links = Links.End
        while (link is Link) {
            turned = Link(link.waiter, turned)
            link = link.next
        }
        return turned
    }

    private fun lengthOf(from: Links): Int {
        var link = from
        var length = 0
        while (link is Link) {
            length++
            link = link.next
        }
        return length
    }

    /** Free permits now (tests). */
    fun available(): Int =
        when (val s = stand.load()) {
            is PermitStand.Free -> s.count
            is PermitStand.Queued -> 0
        }
}
