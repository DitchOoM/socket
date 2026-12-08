@file:OptIn(InternalSocketLoopApi::class, ExperimentalForeignApi::class)

package com.ditchoom.socket.epoll

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.socket.NOTHING_BUFFERED
import com.ditchoom.socket.PlatformIOException
import com.ditchoom.socket.SocketClosedException
import com.ditchoom.socket.SocketIOException
import com.ditchoom.socket.closeSocket
import com.ditchoom.socket.loop.DescriptorGate
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.loop.PollHandle
import com.ditchoom.socket.loop.SocketRef
import com.ditchoom.socket.mapErrnoToException
import com.ditchoom.socket.nio.seat.SeatChannel
import com.ditchoom.socket.recvNow
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.ENOTCONN
import platform.posix.SOL_SOCKET
import platform.posix.SO_ERROR
import platform.posix.errno
import platform.posix.getpeername
import platform.posix.getsockopt
import platform.posix.sched_yield
import platform.posix.sockaddr_storage
import platform.posix.socklen_tVar
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * [SeatChannel] on the non-blocking TCP descriptor [fd], which it owns. Every call that names the number is inside the
 * [gate], and so is a loop's seat from the moment it watches the socket until it lets go; the last one out of the closed
 * gate runs [teardown] and closes the number. So neither a system call nor an `epoll_ctl` ever names a number the process
 * has since given to another connection.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class EpollChannel(
    private val fd: Int,
) : SeatChannel {
    private val gate = DescriptorGate()

    /** Gathers inside their system call now: they read the memory of callers who may have stopped waiting. */
    private val gathering = AtomicInt(0)

    /** What must happen while the descriptor is still open and nobody is using it, such as freeing TLS. Set before use. */
    var teardown: () -> Unit = {}

    val isOpen: Boolean get() = gate.isOpen

    override val socket = SocketRef(::leave) { if (gate.enter()) PollHandle.Descriptor(fd) else PollHandle.NotPolled }

    /** Runs [block] with the descriptor, whose number cannot be freed under it. */
    inline fun <T> use(block: (fd: Int) -> T): T {
        if (!gate.enter()) throw SocketClosedException.General("Socket is closed.")
        try {
            return block(fd)
        } finally {
            leave()
        }
    }

    /** [use], or [closed] once the socket closed. */
    inline fun <T> useOr(
        closed: T,
        block: (fd: Int) -> T,
    ): T {
        if (!gate.enter()) return closed
        try {
            return block(fd)
        } finally {
            leave()
        }
    }

    fun leave() {
        if (gate.leave()) release()
    }

    private fun release() {
        try {
            teardown()
        } finally {
            closeSocket(fd)
        }
    }

    override fun read(into: PlatformBuffer): Int {
        val room = into.remaining()
        val got =
            use { fd ->
                val native = into.nativeMemoryAccess
                val managed = into.managedMemoryAccess
                when {
                    native != null -> recvNow(fd, (native.nativeAddress + into.position()).toCPointer()!!, room)
                    managed != null ->
                        managed.backingArray.usePinned { recvNow(fd, it.addressOf(managed.arrayOffset + into.position()), room) }
                    else -> throw SocketIOException("The read buffer has no memory the kernel can write to")
                }
            }
        return when {
            got > 0 -> {
                into.position(into.position() + got)
                got
            }
            got == 0 -> -1
            got == NOTHING_BUFFERED -> 0
            else -> throw mapErrnoToException(-got, "recv")
        }
    }

    /** Counted before it looks at the gate, and [closeNow] closes the gate before it looks at the count: one sees the other. */
    override fun write(
        sources: Array<ReadBuffer?>,
        count: Int,
    ): Long {
        gathering.incrementAndFetch()
        try {
            return use { fd -> sendGather(fd, sources, count) }
        } finally {
            gathering.decrementAndFetch()
        }
    }

    /** `SO_ERROR` is 0 while a connect is still on its way too, so a connect is complete only once there is a peer. */
    override fun finishConnect(): Boolean =
        use { fd ->
            memScoped {
                val error = alloc<IntVar>()
                val length = alloc<socklen_tVar>()
                length.value = sizeOf<IntVar>().convert()
                if (getsockopt(fd, SOL_SOCKET, SO_ERROR, error.ptr, length.ptr) != 0) throw mapErrnoToException(errno, "connect")
                if (error.value != 0) throw mapErrnoToException(error.value, "connect")
                val peer = alloc<sockaddr_storage>()
                length.value = sizeOf<sockaddr_storage>().convert()
                if (getpeername(fd, peer.ptr.reinterpret(), length.ptr) == 0) return true
                val why = errno
                if (why == ENOTCONN) false else throw mapErrnoToException(why, "connect")
            }
        }

    /**
     * Nothing uses the socket from now on, and a gather in its system call has left it: a caller who gave up a write frees
     * its buffer next. That call never blocks, so the wait is the length of one copy into the kernel.
     */
    override fun closeNow() {
        if (gate.close()) release()
        while (gathering.load() != 0) sched_yield()
    }

    override fun failureOf(failure: Exception): Throwable =
        if (failure is PlatformIOException) failure else SocketClosedException.General("Socket failed on its loop", failure)
}
