@file:OptIn(ObsoleteWorkersApi::class, ExperimentalForeignApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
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
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker

/** A worker is a platform thread of its own; the loop blocks only in its poller, so nothing else shares it. */
@InternalIoApi
actual class LoopThread actual constructor(
    name: String,
    private val body: Runnable,
) {
    private val worker = Worker.start(name = name)

    actual fun start() {
        worker.executeAfter(0L) {
            body.run()
            worker.requestTermination(processScheduledJobs = false)
        }
    }

    actual val isCurrent: Boolean get() = Worker.current == worker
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

@InternalIoApi
actual fun hostProcessors(): Int = hostProcessorsAvailable()
