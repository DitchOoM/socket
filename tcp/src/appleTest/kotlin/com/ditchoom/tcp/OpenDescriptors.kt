@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.S_IFMT
import platform.posix.S_IFSOCK
import platform.posix.closedir
import platform.posix.fstat
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.stat

/**
 * The number of file descriptors this process holds right now.
 *
 * Counts the numeric entries of `/dev/fd`, which the kernel builds from the process's descriptor
 * table at the moment of the listing, so it sees every kind of descriptor (sockets, kqueues, pipes)
 * and needs no limit to be hit. The directory stream holds one descriptor itself; it is not counted.
 */
internal fun openDescriptorCount(): Int {
    val directory =
        opendir("/dev/fd")
            ?: throw TransportException(
                IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5), PlatformDetail.Text("cannot list /dev/fd")),
            )
    var entries = 0
    try {
        while (true) {
            val entry = readdir(directory) ?: break
            val name = entry.pointed.d_name.toKString()
            if (name.isNotEmpty() && name.all { it.isDigit() }) entries++
        }
    } finally {
        closedir(directory)
    }
    return entries - 1
}

/**
 * The number of sockets this process holds right now: the descriptors of `/dev/fd` that [fstat] reports as sockets. Unlike
 * [openDescriptorCount] it does not see the directory stream of the listing, nor a short-lived descriptor of the runtime or of
 * Network.framework that exists at the instant of the listing (one made the count one too high, for good, on a loaded machine).
 */
internal fun openSocketCount(): Int {
    val directory =
        opendir("/dev/fd")
            ?: throw TransportException(
                IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5), PlatformDetail.Text("cannot list /dev/fd")),
            )
    var sockets = 0
    try {
        while (true) {
            val entry = readdir(directory) ?: break
            val name = entry.pointed.d_name.toKString()
            if (name.isEmpty() || !name.all { it.isDigit() }) continue
            memScoped {
                val info = alloc<stat>()
                if (fstat(name.toInt(), info.ptr) == 0 && (info.st_mode.toInt() and S_IFMT) == S_IFSOCK) sockets++
            }
        }
    } finally {
        closedir(directory)
    }
    return sockets
}
