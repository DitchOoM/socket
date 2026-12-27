@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.transport

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.posix.FD_CLOEXEC
import platform.posix.F_SETFD
import platform.posix.SOCK_DGRAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.fcntl
import platform.posix.setsockopt
import platform.posix.socket

/** A datagram socket to ask the routes with, or -1. Darwin has no flag on `socket(2)`: it is put under close-on-exec at once. */
internal fun routeProbe(family: Int): Int = noSigpipe(socket(family, SOCK_DGRAM, 0)).also { if (it >= 0) fcntl(it, F_SETFD, FD_CLOEXEC) }

private fun noSigpipe(fd: Int): Int {
    if (fd < 0) return fd
    memScoped {
        val on = alloc<IntVar>().apply { value = 1 }
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, on.ptr, sizeOf<IntVar>().convert())
    }
    return fd
}
