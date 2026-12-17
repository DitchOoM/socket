@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class, InternalDatagramLoopApi::class, ObsoleteWorkersApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.LinkWaits
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.cinterop.usePinned
import platform.posix.F_SETFL
import platform.posix.O_NONBLOCK
import platform.posix.POLLERR
import platform.posix.POLLHUP
import platform.posix.POLLIN
import platform.posix.close
import platform.posix.fcntl
import platform.posix.open
import platform.posix.O_RDONLY
import platform.posix.pipe
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.read
import platform.posix.write
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker
import kotlin.test.assertIs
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
        assertIs<LinkWaits.Readiness>(waits)
        return waits.fd
    }

    /** Polls the socket and the wake pipe; the number of descriptors ready. */
    private fun pollOnce(): Int =
        memScoped {
            val fds = allocArray<pollfd>(2)
            fds[0].fd = fd()
            fds[0].events = POLLIN.convert()
            fds[1].fd = wakeRead
            fds[1].events = POLLIN.convert()
            val ready = poll(fds, 2.convert(), boundMillis)
            if (fds[1].revents.toInt() != 0) {
                val sink = ByteArray(8)
                sink.usePinned { read(wakeRead, it.addressOf(0), 8.convert()) }
            }
            // An error or a hang-up is a socket with something to say, as epoll reports it.
            val socketReady = fds[0].revents.toInt() and (POLLIN or POLLERR or POLLHUP) != 0
            if (socketReady || fds[1].revents.toInt() != 0) ready else 0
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

    override fun close() {
        close(wakeRead)
        close(wakeWrite)
    }
}

internal actual fun waiterFor(link: DatagramLink): LinkWaiter = PollWaiter(link)

internal actual val linkTestFactory: BufferFactory = BufferFactory.deterministic()

/** Whether the kernel lists `::1` among its IPv6 addresses (`/proc/net/if_inet6`), asked of the kernel and not of the engine under test. */
internal actual fun hostHasIpv6Loopback(): Boolean {
    val fd = open("/proc/net/if_inet6", O_RDONLY)
    if (fd < 0) return false
    val chunk = ByteArray(4096)
    val read = chunk.usePinned { read(fd, it.addressOf(0), chunk.size.convert()) }
    close(fd)
    return read > 0 && chunk.decodeToString(0, read.toInt()).contains("00000000000000000000000000000001")
}

internal actual fun onAnotherThread(block: () -> Unit) {
    val worker = Worker.start()
    try {
        worker.execute(kotlin.native.concurrent.TransferMode.SAFE, { block }) { it() }.result
    } finally {
        worker.requestTermination().result
    }
}
