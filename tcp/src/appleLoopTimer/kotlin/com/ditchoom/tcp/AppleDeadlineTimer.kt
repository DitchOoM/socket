@file:OptIn(ExperimentalForeignApi::class, ObsoleteWorkersApi::class, InternalIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.DeadlineQueue
import com.ditchoom.io.loop.withinTurn
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Runnable
import platform.posix.CLOCK_MONOTONIC
import platform.posix.CLOCK_REALTIME
import platform.posix.clock_gettime
import platform.posix.pthread_cond_init
import platform.posix.pthread_cond_signal
import platform.posix.pthread_cond_t
import platform.posix.pthread_cond_timedwait
import platform.posix.pthread_cond_wait
import platform.posix.pthread_mutex_init
import platform.posix.pthread_mutex_lock
import platform.posix.pthread_mutex_t
import platform.posix.pthread_mutex_unlock
import platform.posix.timespec
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker

/**
 * The deadlines of this process's Network.framework TCP waits: one thread, started by the first, that sleeps until the
 * earliest of them. A [DeadlineQueue] (the loop's own heap, fed lock-free from any thread) holds them; arming one wakes the
 * thread only when it is due before the time the thread sleeps for, so the deadline a read arms (seconds away, later than
 * the one the thread already sleeps for, or the first) costs the reader an allocation and a push, and a disposed one is
 * dropped when the thread next looks. This replaces `withTimeout`, which started a coroutine per wait and put a job on a
 * K/N worker's timer queue, waking that thread, for every wait.
 */
internal object AppleDeadlineTimer : DeadlineTimer {
    private val queue = DeadlineQueue()
    private val started = AtomicBoolean(false)

    /** The time the thread sleeps until: 0 while it runs, [Long.MAX_VALUE] while it sleeps with nothing due. */
    private val sleepsUntil = AtomicLong(0L)
    private val mutex = nativeHeap.alloc<pthread_mutex_t>().also { pthread_mutex_init(it.ptr, null) }
    private val cond = nativeHeap.alloc<pthread_cond_t>().also { pthread_cond_init(it.ptr, null) }

    override fun arm(
        delayNanos: Long,
        action: Runnable,
    ): DisposableHandle {
        val now = monotonicNanos()
        val due = if (delayNanos > Long.MAX_VALUE - now) Long.MAX_VALUE - 1 else now + delayNanos
        val node = queue.node(due, action)
        if (started.compareAndSet(expectedValue = false, newValue = true)) start()
        queue.arm(node)
        // Pushed before the sleep's time is read: a thread that sleeps meanwhile sees the inbox (see sleep) or is woken here.
        if (due < sleepsUntil.load()) wake()
        return node
    }

    private fun start() {
        // drained: what falls due together fires in a turn (run)
        val worker = Worker.start(name = "tcp-deadlines")
        worker.executeAfter(0L) { run() }
    }

    private fun run() {
        while (true) {
            val now = monotonicNanos()
            withinTurn { queue.fireDue(now) }
            sleep(queue.nextDue(now).fold(none = { Long.MAX_VALUE }, due = { it }))
        }
    }

    /** Sleeps until [due] or a wake, holding the mutex from the inbox check to the wait so an arm's wake is never lost. */
    private fun sleep(due: Long) {
        pthread_mutex_lock(mutex.ptr)
        sleepsUntil.store(due)
        if (!queue.hasInbox()) {
            if (due == Long.MAX_VALUE) {
                pthread_cond_wait(cond.ptr, mutex.ptr)
            } else {
                val remaining = due - monotonicNanos()
                if (remaining > 0) timedWait(remaining)
            }
        }
        sleepsUntil.store(0L)
        pthread_mutex_unlock(mutex.ptr)
    }

    private fun timedWait(remainingNanos: Long) {
        kotlinx.cinterop.memScoped {
            val at = alloc<timespec>()
            clock_gettime(CLOCK_REALTIME.toUInt(), at.ptr)
            val total = at.tv_nsec + remainingNanos % NANOS_PER_SECOND
            at.tv_sec += remainingNanos / NANOS_PER_SECOND + total / NANOS_PER_SECOND
            at.tv_nsec = total % NANOS_PER_SECOND
            pthread_cond_timedwait(cond.ptr, mutex.ptr, at.ptr)
        }
    }

    private fun wake() {
        pthread_mutex_lock(mutex.ptr)
        pthread_cond_signal(cond.ptr)
        pthread_mutex_unlock(mutex.ptr)
    }

    private fun monotonicNanos(): Long =
        kotlinx.cinterop.memScoped {
            val at = alloc<timespec>()
            clock_gettime(CLOCK_MONOTONIC.toUInt(), at.ptr)
            at.tv_sec * NANOS_PER_SECOND + at.tv_nsec
        }

    private const val NANOS_PER_SECOND = 1_000_000_000L
}
