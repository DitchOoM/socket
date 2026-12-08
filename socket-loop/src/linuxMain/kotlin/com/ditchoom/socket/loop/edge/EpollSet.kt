@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.socket.loop.edge

import com.ditchoom.socket.loop.DescriptorGate
import com.ditchoom.socket.loop.InternalSocketLoopApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.linux.EFD_CLOEXEC
import platform.linux.EFD_NONBLOCK
import platform.linux.EPOLLIN
import platform.linux.EPOLL_CLOEXEC
import platform.linux.EPOLL_CTL_ADD
import platform.linux.EPOLL_CTL_DEL
import platform.linux.EPOLL_CTL_MOD
import platform.linux.epoll_create1
import platform.linux.epoll_ctl
import platform.linux.epoll_event
import platform.linux.epoll_wait
import platform.linux.eventfd
import platform.posix.EINTR
import platform.posix.errno
import platform.posix.read
import platform.posix.write
import platform.posix.close as closeDescriptor

/** The OS refused a poller, or refused to watch a socket. */
@InternalSocketLoopApi
class PollRefused(
    val errno: Int,
) : IllegalStateException()

/** The socket closed before its seat reached the loop: there is nothing to watch. */
@InternalSocketLoopApi
class SeatedClosed : IllegalStateException()

internal fun refuseClosed(): Nothing = throw SeatedClosed()

/** The kernel's side of a [com.ditchoom.socket.loop.SeatPoller]: one epoll and the eventfd that wakes it. The loop's, but for [wake]. */
internal class EpollSet {
    private val epoll = opened(epoll_create1(EPOLL_CLOEXEC))
    private val waker = opened(eventfd(0.convert(), EFD_NONBLOCK or EFD_CLOEXEC)) { closeDescriptor(epoll) }
    private val wakers = DescriptorGate()
    val events = nativeHeap.allocArray<epoll_event>(MAX_EVENTS)

    init {
        control(EPOLL_CTL_ADD, waker, EPOLLIN.toUInt(), WAKE)
    }

    /** Watches [fd]; [onRefused] runs before a refusal is thrown. */
    fun add(
        fd: Int,
        wanted: UInt,
        token: Int,
        onRefused: () -> Unit,
    ) {
        val refused = control(EPOLL_CTL_ADD, fd, wanted, token.toULong())
        if (refused == 0) return
        onRefused()
        throw PollRefused(refused)
    }

    fun change(
        fd: Int,
        wanted: UInt,
        token: Int,
    ) {
        val refused = control(EPOLL_CTL_MOD, fd, wanted, token.toULong())
        if (refused != 0) throw PollRefused(refused)
    }

    fun drop(fd: Int) {
        control(EPOLL_CTL_DEL, fd, 0u, 0u)
    }

    /** Waits [millis] (-1: for as long as it takes): how many events [found] has, the waker's among them. */
    fun wait(millis: Int): Int {
        val found = epoll_wait(epoll, events, MAX_EVENTS, millis)
        if (found >= 0) return found
        val failure = errno
        // A signal ended the wait: the loop looks at its work and waits again.
        if (failure == EINTR) return 0
        throw PollRefused(failure)
    }

    /** Calls [ready] with the token and events of the [i]th event found, unless it was a wake, which this takes. */
    inline fun found(
        i: Int,
        ready: (token: Int, events: UInt) -> Unit,
    ) {
        val event = events[i]
        val data = event.data.u64
        if (data == WAKE) drainWaker() else ready(data.toInt(), event.events)
    }

    /** However many wakes since the last, an eventfd is drained by one read. */
    fun drainWaker() =
        memScoped {
            val count = alloc<ULongVar>()
            read(waker, count.ptr, sizeOf<ULongVar>().convert())
            Unit
        }

    /** Any thread. An eventfd's count outlives the write, so a wake that lands before the wait ends that wait. */
    fun wake() {
        if (!wakers.enter()) return
        memScoped {
            val one = alloc<ULongVar>()
            one.value = 1u
            // Refused only when the count is full: the loop is already owed a wake.
            write(waker, one.ptr, sizeOf<ULongVar>().convert())
        }
        if (wakers.leave()) closeDescriptor(waker)
    }

    /** Once. */
    fun close() {
        closeDescriptor(epoll)
        nativeHeap.free(events.rawValue)
        if (wakers.close()) closeDescriptor(waker)
    }

    /** 0, or the errno it was refused with. */
    private fun control(
        op: Int,
        fd: Int,
        wanted: UInt,
        data: ULong,
    ): Int =
        memScoped {
            val event = alloc<epoll_event>()
            event.events = wanted
            event.data.u64 = data
            if (epoll_ctl(epoll, op, fd, event.ptr) == 0) 0 else errno
        }

    internal companion object {
        const val MAX_EVENTS = 1024

        /** The eventfd's data: no token is negative. */
        val WAKE = ULong.MAX_VALUE

        fun opened(
            fd: Int,
            otherwise: () -> Unit = {},
        ): Int {
            if (fd >= 0) return fd
            val refused = errno
            otherwise()
            throw PollRefused(refused)
        }
    }
}
