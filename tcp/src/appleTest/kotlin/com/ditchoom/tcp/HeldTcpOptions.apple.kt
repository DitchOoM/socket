@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.TcpConnection
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.IPPROTO_TCP
import platform.posix.SOL_SOCKET
import platform.posix.SO_KEEPALIVE
import platform.posix.TCP_NODELAY
import platform.posix.closedir
import platform.posix.getpeername
import platform.posix.getsockname
import platform.posix.getsockopt
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.sockaddr_in6
import platform.posix.sockaddr_storage
import platform.posix.socklen_tVar

internal actual fun prepareToReadTcpOptions() = Unit

/**
 * The accepted socket is among this process's descriptors (Network.framework keeps real BSD sockets): the one whose local port
 * is the listener's and whose peer port is the client's. The kernel is asked, getsockopt, for what it holds.
 */
internal actual suspend fun heldTcpOptions(connection: TcpConnection): HeldTcpOptions {
    val local = connection.localPort()
    val remote = connection.remotePort()
    val directory = opendir("/dev/fd") ?: error("cannot list /dev/fd")
    try {
        while (true) {
            val entry = readdir(directory) ?: break
            val fd =
                entry.pointed.d_name
                    .toKString()
                    .toIntOrNull() ?: continue
            if (portsOf(fd, ::getsockname) == local && portsOf(fd, ::getpeername) == remote) {
                return HeldTcpOptions(
                    noDelay = intOption(fd, IPPROTO_TCP, TCP_NODELAY) != 0,
                    keepAlive = intOption(fd, SOL_SOCKET, SO_KEEPALIVE) != 0,
                )
            }
        }
    } finally {
        closedir(directory)
    }
    error("no descriptor of this process is the accepted socket (local $local, remote $remote)")
}

private fun portsOf(
    fd: Int,
    ask: (Int, kotlinx.cinterop.CPointer<sockaddr>?, kotlinx.cinterop.CPointer<socklen_tVar>?) -> Int,
): Int =
    memScoped {
        val address = alloc<sockaddr_storage>()
        val length = alloc<socklen_tVar>()
        length.value = sizeOf<sockaddr_storage>().convert()
        if (ask(fd, address.ptr.reinterpret(), length.ptr) != 0) return@memScoped -1
        val port =
            when (address.ss_family.toInt()) {
                AF_INET ->
                    address.ptr
                        .reinterpret<sockaddr_in>()
                        .pointed.sin_port
                AF_INET6 ->
                    address.ptr
                        .reinterpret<sockaddr_in6>()
                        .pointed.sin6_port
                else -> return@memScoped -1
            }
        // Network byte order.
        ((port.toInt() and 0xff) shl 8) or ((port.toInt() shr 8) and 0xff)
    }

private fun intOption(
    fd: Int,
    level: Int,
    name: Int,
): Int =
    memScoped {
        val value = alloc<IntVar>()
        val length = alloc<socklen_tVar>()
        length.value = sizeOf<IntVar>().convert()
        check(getsockopt(fd, level, name, value.ptr, length.ptr) == 0) { "getsockopt($level, $name) failed" }
        value.value
    }
