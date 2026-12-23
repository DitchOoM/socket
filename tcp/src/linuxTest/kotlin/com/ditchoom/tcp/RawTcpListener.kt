@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_REUSEADDR
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.memset
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar

/** A bare listening TCP socket on 127.0.0.1: the kernel completes a client's connect; the test decides what the peer says. */
internal class RawTcpListener private constructor(
    private val fd: Int,
    val port: Int,
) {
    private var accepted = -1

    /** Accepts the connection already waiting and sends [bytes] on it. */
    fun acceptAndSend(bytes: ByteArray) {
        accepted = accept(fd, null, null)
        check(accepted >= 0) { "accept failed" }
        bytes.usePinned { send(accepted, it.addressOf(0), bytes.size.convert(), MSG_NOSIGNAL) }
    }

    fun close() {
        if (accepted >= 0) close(accepted)
        close(fd)
    }

    companion object {
        fun open(at: Int = 0): RawTcpListener {
            val fd = socket(AF_INET, SOCK_STREAM, 0)
            check(fd >= 0) { "socket failed" }
            memScoped {
                // A port a test names was another listener's a moment ago.
                val on = alloc<IntVar>()
                on.value = 1
                check(setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, on.ptr, sizeOf<IntVar>().convert()) == 0) { "SO_REUSEADDR failed" }
            }
            val port =
                memScoped {
                    val address = alloc<sockaddr_in>()
                    memset(address.ptr, 0, sizeOf<sockaddr_in>().convert())
                    address.sin_family = AF_INET.convert()
                    address.sin_port = (((at and 0xFF) shl 8) or ((at shr 8) and 0xFF)).convert()
                    address.sin_addr.s_addr = 0x0100007Fu // 127.0.0.1, little-endian host
                    check(bind(fd, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0) { "bind failed" }
                    check(listen(fd, 4) == 0) { "listen failed" }
                    val length = alloc<socklen_tVar>()
                    length.value = sizeOf<sockaddr_in>().convert()
                    check(getsockname(fd, address.ptr.reinterpret(), length.ptr) == 0) { "getsockname failed" }
                    val network = address.sin_port.toInt()
                    ((network and 0xFF) shl 8) or ((network shr 8) and 0xFF)
                }
            return RawTcpListener(fd, port)
        }
    }
}

/** A write to a peer that reset must be an error, never the SIGPIPE that ends the process: `MSG_NOSIGNAL` of bits/socket.h. */
private const val MSG_NOSIGNAL = 0x4000
