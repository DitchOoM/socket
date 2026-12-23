@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.udp

import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.setsockopt

/**
 * [fd], if it is one, told to answer a send that cannot go (the peer is gone, or the system took the socket back, as iOS does to a
 * suspended app) with `EPIPE` and not with SIGPIPE, which ends the whole process. Darwin has no flag for it on `send` (no `MSG_NOSIGNAL`), so
 * every socket made here goes through this call, and the rule Z:sigpipe-socket refuses the bare `socket(`.
 */
internal fun noSigpipe(fd: Int): Int {
    if (fd >= 0) {
        memScoped {
            val on = alloc<kotlinx.cinterop.IntVar>()
            on.value = 1
            setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, on.ptr, sizeOf<kotlinx.cinterop.IntVar>().convert())
        }
    }
    return fd
}
