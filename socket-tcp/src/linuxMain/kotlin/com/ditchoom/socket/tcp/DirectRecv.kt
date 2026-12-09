package com.ditchoom.socket.tcp

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.MSG_DONTWAIT
import platform.posix.errno
import platform.posix.recv

/**
 * One non-blocking `recv` on the caller's thread: bytes received (0 is the peer's end), or `-errno`; `-EAGAIN` means
 * nothing is buffered, so the read waits through io_uring. EINTR is retried. Call it only while the descriptor is held
 * ([SocketDescriptor.withOpen]), so the number cannot be closed and reused under the call.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun recvNow(
    fd: Int,
    ptr: CPointer<ByteVar>,
    size: Int,
): Int {
    while (true) {
        val n = recv(fd, ptr, size.convert(), MSG_DONTWAIT).toInt()
        if (n >= 0) return n
        val e = errno
        if (e != EINTR) return -e
    }
}

internal const val NOTHING_BUFFERED: Int = -EAGAIN

/**
 * Keeps a reader that always finds data from monopolising its thread: every [EVERY]th direct read is preceded by a
 * yield, taken before the `recv` so a cancellation there holds no bytes. One reader per socket at a time.
 */
internal class DirectReadFairness {
    private var direct = 0

    fun yieldDue(): Boolean {
        if (++direct < EVERY) return false
        direct = 0
        return true
    }

    /** The read waited for the socket (a suspension happened anyway). */
    fun waited() {
        direct = 0
    }

    private companion object {
        const val EVERY = 64
    }
}
