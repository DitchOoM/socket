@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ObsoleteWorkersApi::class, ExperimentalForeignApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.coroutines.Runnable
import platform.posix.CLOCK_MONOTONIC
import platform.posix.clock_gettime
import platform.posix.getenv
import platform.posix.timespec
import kotlin.concurrent.Volatile
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker

/** A worker is a platform thread of its own, made at [start]; the loop blocks only in its poller, so nothing else shares it. */
@InternalIoApi
actual class LoopThread actual constructor(
    private val name: String,
    private val body: Runnable,
) {
    private sealed interface Thread {
        data object None : Thread

        class Of(
            val worker: Worker,
        ) : Thread
    }

    @Volatile
    private var thread: Thread = Thread.None

    actual fun start() {
        val worker = Worker.start(name = name)
        thread = Thread.Of(worker)
        worker.executeAfter(0L) {
            body.run()
            val _ = worker.requestTermination(processScheduledJobs = false)
        }
    }

    actual fun isCurrent(): Boolean =
        when (val now = thread) {
            Thread.None -> false
            is Thread.Of -> Worker.current == now.worker
        }
}

@InternalIoApi
actual fun monotonicNanos(): Long =
    memScoped {
        val now = alloc<timespec>()
        clock_gettime(CLOCK_MONOTONIC, now.ptr)
        now.tv_sec * 1_000_000_000L + now.tv_nsec
    }

@InternalIoApi
actual fun hostSetting(name: String): HostSetting =
    when (val value = getenv(name)) {
        null -> HostSetting.Unset
        else -> HostSetting.Set(value.toKString())
    }

internal actual fun hostProcessors(): Int = hostProcessorsAvailable()

/**
 * As on the JVM up to four processors, then one for four of them. The dispatcher's threads sleep between any two tasks here, where the
 * JVM's look around first: the fewer loops wake them, each with more at once, the fewer sleeps a message costs.
 */
internal actual fun loopsFor(processors: Int): Int = minOf(processors / 2, maxOf(2, processors / 4)).coerceIn(1, 4)

/**
 * [monotonicNanos] for a caller that makes nothing on the way: [at] points to [reading], both made once by the caller (a pointer and a
 * `memScoped` area are objects in Kotlin/Native, and the io_uring loop's recorder reads the clock on every turn).
 */
internal fun readMonotonicWithoutAllocating(
    at: CPointer<timespec>,
    reading: timespec,
): Long {
    clock_gettime(CLOCK_MONOTONIC, at)
    return reading.tv_sec * 1_000_000_000L + reading.tv_nsec
}
