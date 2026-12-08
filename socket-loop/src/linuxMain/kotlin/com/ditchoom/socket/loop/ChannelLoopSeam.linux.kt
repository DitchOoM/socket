@file:OptIn(ObsoleteWorkersApi::class, ExperimentalForeignApi::class)

package com.ditchoom.socket.loop

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.coroutines.Runnable
import platform.posix.CLOCK_MONOTONIC
import platform.posix._SC_NPROCESSORS_ONLN
import platform.posix.clock_gettime
import platform.posix.getenv
import platform.posix.sysconf
import platform.posix.timespec
import kotlinx.cinterop.toKString
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker

/** An epoll descriptor's registration. Not written yet: the epoll loop is the next step on this seam. */
@InternalSocketLoopApi
actual class SeatKey {
    actual val isValid: Boolean get() = TODO("epoll: the seat's registration is valid until its descriptor is closed or unseated")

    actual var interest: Int
        get() = TODO("epoll: the registered mask, as Ops bits")
        set(@Suppress("UNUSED_PARAMETER") value) {
            TODO("epoll: EPOLL_CTL_MOD")
        }
}

/** Not written yet: epoll (`epoll_create1`, `epoll_ctl`, `epoll_wait`, an eventfd for [wake]). */
@InternalSocketLoopApi
actual class SeatPoller : Poller {
    actual fun seat(
        socket: SocketRef,
        ops: Int,
        token: Int,
    ): SeatKey = TODO("epoll: EPOLL_CTL_ADD of the socket's descriptor with the token in the event data")

    actual fun unseat(key: SeatKey): Int = TODO("epoll: EPOLL_CTL_DEL, then the token")

    actual override fun add(
        socket: SocketRef,
        token: Int,
    ) {
        TODO("epoll: seat for reads")
    }

    actual override fun remove(token: Int) {
        TODO("epoll")
    }

    actual override fun interest(
        token: Int,
        write: WriteInterest,
    ) {
        TODO("epoll")
    }

    actual override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause = TODO("epoll: epoll_wait with the deadline's timeout, ready bits as Ops")

    actual override fun wake() {
        TODO("epoll: write the eventfd")
    }

    actual override fun close() {
        TODO("epoll: close the epoll descriptor and the eventfd")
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
actual fun hostSetting(name: String): String? = getenv(name)?.toKString()

@InternalSocketLoopApi
actual fun hostProcessors(): Int = sysconf(_SC_NPROCESSORS_ONLN).toInt().coerceAtLeast(1)
