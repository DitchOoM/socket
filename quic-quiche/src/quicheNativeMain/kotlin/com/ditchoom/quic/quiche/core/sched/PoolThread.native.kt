@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ObsoleteWorkersApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.loop.Published
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker

/**
 * A worker of its own. It parks in the worker's job queue; a wake is an empty job, which a park that comes after it
 * finds queued and returns for.
 *
 * A worker that has ended refuses a job by a throw, and a waker can come that late: it found the thread parked, and before
 * its job came the thread woke by itself, saw its pool stopped and ended. So the thread and each waker under way are counted,
 * the last one out ends the worker, and a wake after that does nothing.
 */
@Published
internal actual class PoolThread(
    private val worker: Worker,
) {
    /** The thread itself, until its body returned, and the wakes under way. */
    private val users = AtomicInt(1)

    actual fun unpark() {
        if (!enter()) return
        worker.executeAfter(0L) {}
        leave()
    }

    actual fun park() {
        worker.park(PARK_MICROS, process = true)
    }

    private fun enter(): Boolean {
        while (true) {
            val now = users.load()
            if (now == 0) return false
            if (users.compareAndSet(now, now + 1)) return true
        }
    }

    /** One user fewer: once by the thread, after its body returned, and once by each wake. The last ends the worker. */
    fun leave() {
        if (users.decrementAndFetch() == 0) {
            val _ = worker.requestTermination(processScheduledJobs = false)
        }
    }
}

/** The worker runs [body] to its end and then terminates; it is not reused, so its thread is not churned. */
internal actual fun startPoolThread(
    name: String,
    body: (PoolThread) -> Unit,
) {
    // drained: each lane it takes is a turn (PoolWorker.runOn)
    val worker = Worker.start(name = name)
    worker.executeAfter(0L) {
        val thread = PoolThread(worker)
        body(thread)
        thread.leave()
    }
}

/** A park's longest wait; the caller parks again when it was not woken. */
private const val PARK_MICROS = 3_600_000_000L
