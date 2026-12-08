@file:OptIn(ObsoleteWorkersApi::class, ExperimentalForeignApi::class)

package com.ditchoom.socket.loop

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.coroutines.Runnable
import platform.posix.CLOCK_MONOTONIC
import platform.posix._SC_NPROCESSORS_ONLN
import platform.posix.clock_gettime
import platform.posix.getenv
import platform.posix.sysconf
import platform.posix.timespec
import kotlin.concurrent.Volatile
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker

@InternalSocketLoopApi
actual fun newSeatPoller(): SeatPoller = SeatPoller()

/** A worker is a platform thread of its own, made by [start]; the loop blocks only in its poller, so nothing else shares it. */
@InternalSocketLoopApi
actual class LoopThread actual constructor(
    private val name: String,
    private val body: Runnable,
) {
    private sealed interface Started {
        data object No : Started

        class On(
            val worker: Worker,
        ) : Started
    }

    @Volatile
    private var started: Started = Started.No

    actual fun start() {
        val worker = Worker.start(name = name)
        started = Started.On(worker)
        worker.executeAfter(0L) {
            body.run()
            worker.requestTermination(processScheduledJobs = false)
        }
    }

    actual val isCurrent: Boolean get() = started.let { it is Started.On && Worker.current == it.worker }
}

@InternalSocketLoopApi
actual fun monotonicNanos(): Long =
    memScoped {
        val now = alloc<timespec>()
        clock_gettime(CLOCK_MONOTONIC, now.ptr)
        now.tv_sec * 1_000_000_000L + now.tv_nsec
    }

@InternalSocketLoopApi
actual fun hostSetting(name: String): HostSetting =
    when (val value = getenv(name)) {
        null -> HostSetting.Unset
        else -> HostSetting.Set(value.toKString())
    }

@InternalSocketLoopApi
actual fun hostProcessors(): Int = sysconf(_SC_NPROCESSORS_ONLN).toInt().coerceAtLeast(1)
