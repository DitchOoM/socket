@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.posix.IPPROTO_TCP
import platform.posix.SOL_SOCKET
import platform.posix.SO_KEEPALIVE
import platform.posix.TCP_NODELAY
import platform.posix.getsockopt
import platform.posix.socklen_tVar

internal actual fun prepareToReadTcpOptions() = Unit

internal actual suspend fun heldTcpOptions(connection: TcpConnection): HeldTcpOptions =
    when (connection) {
        is LinuxSocketWrapper -> connection.withDescriptorNow { held(it) }
        is LinuxTcpConnection -> connection.withDescriptorNow { held(it) }
        else -> error("not a Linux socket: $connection")
    }

private fun held(fd: Int) =
    HeldTcpOptions(
        noDelay = intOption(fd, IPPROTO_TCP, TCP_NODELAY) != 0,
        keepAlive = intOption(fd, SOL_SOCKET, SO_KEEPALIVE) != 0,
    )

private fun intOption(
    fd: Int,
    level: Int,
    name: Int,
): Int =
    memScoped {
        val value = alloc<kotlinx.cinterop.IntVar>()
        val length = alloc<socklen_tVar>()
        length.value = sizeOf<kotlinx.cinterop.IntVar>().convert()
        check(getsockopt(fd, level, name, value.ptr, length.ptr) == 0) { "getsockopt($level, $name) failed" }
        value.value
    }
