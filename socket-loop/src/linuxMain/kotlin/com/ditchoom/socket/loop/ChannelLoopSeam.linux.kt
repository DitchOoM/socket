@file:OptIn(ObsoleteWorkersApi::class, ExperimentalForeignApi::class)

package com.ditchoom.socket.loop

import com.ditchoom.socket.loop.edge.epollNotWritten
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
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker

/** An epoll descriptor's registration. Not written yet: the epoll loop is the next step on this seam. */
@InternalSocketLoopApi
actual class SeatKey {
    actual val isValid: Boolean get() = epollNotWritten()

    actual var interest: Int
        get() = epollNotWritten()
        set(
            @Suppress("UNUSED_PARAMETER") value
        ) {
            epollNotWritten()
        }
}

/** Not written yet: epoll (`epoll_create1`, `epoll_ctl`, `epoll_wait`, an eventfd for [wake]). */
@InternalSocketLoopApi
actual class SeatPoller : Poller {
    actual fun seat(
        socket: SocketRef,
        ops: Int,
        token: Int,
    ): SeatKey = epollNotWritten()

    actual fun unseat(key: SeatKey): Int = epollNotWritten()

    actual override fun add(
        socket: SocketRef,
        token: Int,
    ) {
        epollNotWritten()
    }

    actual override fun remove(token: Int) {
        epollNotWritten()
    }

    actual override fun interest(
        token: Int,
        write: WriteInterest,
    ) {
        epollNotWritten()
    }

    actual override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause = epollNotWritten()

    actual override fun wake() {
        epollNotWritten()
    }

    actual override fun close() {
        epollNotWritten()
    }
}

@InternalSocketLoopApi
actual fun newSeatPoller(): SeatPoller = SeatPoller()

/** A worker is a platform thread of its own; the loop blocks only in its poller, so nothing else shares it. */
@InternalSocketLoopApi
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
