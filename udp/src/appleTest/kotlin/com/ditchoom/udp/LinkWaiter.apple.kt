@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class, InternalDatagramLoopApi::class, ObsoleteWorkersApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.udp.qnet.udp_get_i32
import com.ditchoom.udp.qnet.udp_put_i32
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toLong
import kotlinx.cinterop.usePinned
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_time
import platform.darwin.inet_pton
import platform.posix.AF_INET6
import platform.posix.EINTR
import platform.posix.F_SETFL
import platform.posix.O_NONBLOCK
import platform.posix.POLLERR
import platform.posix.POLLHUP
import platform.posix.POLLIN
import platform.posix.SOCK_DGRAM
import platform.posix.bind
import platform.posix.close
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.pipe
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.read
import platform.posix.sockaddr
import platform.posix.sockaddr_in6
import platform.posix.socket
import platform.posix.write
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker
import kotlin.test.fail

/** `poll(2)` over the link's descriptor and a pipe another thread writes to: the loop's wait, without the loop. */
private class PollWaiter(
    private val link: DatagramLink,
    private val boundMillis: Int = 30_000,
) : LinkWaiter {
    private val wakeRead: Int
    private val wakeWrite: Int

    init {
        val ends = IntArray(2)
        check(ends.usePinned { pipe(it.addressOf(0)) } == 0)
        wakeRead = ends[0]
        wakeWrite = ends[1]
        check(fcntl(wakeRead, F_SETFL, O_NONBLOCK) == 0)
    }

    private fun fd(): Int {
        val waits = link.waits
        check(waits is LinkWaits.Readiness) // not assertIs: that makes a message object on every call
        return waits.fd
    }

    // The descriptors being polled and the sink of the wake pipe live in memory made once, and are read and written as plain
    // integers, so a wait makes no object: the allocation tests count every wait in a pass, and a wait is the harness's.
    private val fds = nativeHeap.allocArray<pollfd>(2)
    private val fdsAddress = fds.toLong()
    private val sink = nativeHeap.allocArray<ByteVar>(8)

    /** Polls the socket and the wake pipe; the number of descriptors ready. */
    private fun pollOnce(): Int {
        udp_put_i32(fdsAddress, fd())
        udp_put_i32(fdsAddress + 4, POLLIN) // events in the low half, revents (zero) in the high half
        udp_put_i32(fdsAddress + 8, wakeRead)
        udp_put_i32(fdsAddress + 12, POLLIN)
        var ready = poll(fds, 2.convert(), boundMillis)
        // A signal ends the call with nothing ready long before the bound: that is not the bound passing.
        while (ready < 0 && errno == EINTR) ready = poll(fds, 2.convert(), boundMillis)
        val socketRevents = udp_get_i32(fdsAddress + 4) ushr 16
        val wakeRevents = udp_get_i32(fdsAddress + 12) ushr 16
        if (wakeRevents != 0) read(wakeRead, sink, 8.convert())
        // An error or a hang-up is a socket with something to say, as epoll reports it.
        val socketReady = socketRevents and (POLLIN or POLLERR or POLLHUP) != 0
        return if (socketReady || wakeRevents != 0) ready else 0
    }

    override fun awaitReadable() {
        if (pollOnce() == 0) fail("nothing became readable in $boundMillis ms")
    }

    override fun awaitReadableOrWoken() {
        pollOnce()
    }

    override fun wake() {
        val one = byteArrayOf(1)
        one.usePinned { write(wakeWrite, it.addressOf(0), 1.convert()) }
    }

    // poll() reads the link's descriptor each time: nothing is registered, so a re-open needs no hand-over.
    override fun beforeReopen() = Unit

    override fun afterReopen() = Unit

    private var closed = false

    // A rig may be closed twice (a test closes one early, the cleanup closes all): the memory goes back once.
    override fun close() {
        if (closed) return
        closed = true
        close(wakeRead)
        close(wakeWrite)
        nativeHeap.free(fds.rawValue)
        nativeHeap.free(sink.rawValue)
    }
}

/** The loop's wait for a link that calls back: its wake releases a semaphore, and no wake is lost between a read that found nothing and the wait. */
private class CallbackWaiter(
    link: DatagramLink,
    private val boundNanos: Long = 30_000_000_000L,
) : LinkWaiter {
    private val semaphore = dispatch_semaphore_create(0)

    init {
        val waits = link.waits
        check(waits is LinkWaits.Callbacks) // not assertIs: that makes a message object on every call
        waits.wake.install { dispatch_semaphore_signal(semaphore) }
    }

    private fun waitOnce(): Boolean = dispatch_semaphore_wait(semaphore, dispatch_time(DISPATCH_TIME_NOW, boundNanos)) == 0L

    override fun awaitReadable() {
        if (!waitOnce()) fail("nothing woke the loop in ${boundNanos / 1_000_000} ms")
    }

    override fun awaitReadableOrWoken() {
        waitOnce()
    }

    override fun wake() {
        dispatch_semaphore_signal(semaphore)
    }

    override fun beforeReopen() = Unit

    override fun afterReopen() = Unit

    override fun close() = Unit
}

internal actual fun waiterFor(link: DatagramLink): LinkWaiter =
    when (link.waits) {
        is LinkWaits.Readiness -> PollWaiter(link)
        is LinkWaits.Callbacks -> CallbackWaiter(link)
        is LinkWaits.Channel, is LinkWaits.Completions -> fail("no waiter for a link that waits on ${link.waits}")
    }

internal actual val linkTestFactory: BufferFactory = BufferFactory.deterministic()

/** Whether this host can bind an IPv6 loopback datagram socket, asked of the kernel and not of the engine under test. */
internal actual fun hostHasIpv6Loopback(): Boolean =
    memScoped {
        val fd = socket(AF_INET6, SOCK_DGRAM, 0)
        if (fd < 0) return@memScoped false
        val address = alloc<sockaddr_in6>()
        address.sin6_len = sizeOf<sockaddr_in6>().convert()
        address.sin6_family = AF_INET6.convert()
        address.sin6_port = 0u
        val parsed = inet_pton(AF_INET6, "::1", address.sin6_addr.ptr)
        val bound = parsed == 1 && bind(fd, address.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in6>().convert()) == 0
        close(fd)
        bound
    }

internal actual fun onAnotherThread(block: () -> Unit) {
    val worker = Worker.start()
    try {
        worker.execute(kotlin.native.concurrent.TransferMode.SAFE, { block }) { it() }.result
    } finally {
        worker.requestTermination().result
    }
}
