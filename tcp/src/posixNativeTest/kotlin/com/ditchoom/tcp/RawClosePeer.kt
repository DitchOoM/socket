@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import platform.posix.AF_INET
import platform.posix.ECONNRESET
import platform.posix.POLLERR
import platform.posix.POLLHUP
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.accept
import platform.posix.bind
import platform.posix.connect
import platform.posix.errno
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.memset
import platform.posix.pollfd
import platform.posix.recv
import platform.posix.send
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How a raw peer's connection ended, as the kernel tells it: [Fin] is a recv of 0, [Reset] a recv failing with ECONNRESET. A
 * peer's stack may hand over what had already arrived before it reports a reset, so what a test asserts is this, not the bytes.
 */
internal enum class RawEnd { Fin, Reset }

/** What a raw peer read until the connection ended: the byte count, and how it ended. */
internal data class RawSeen(
    val bytes: Int,
    val end: RawEnd,
)

/** A connection made with the platform's own POSIX sockets, never this library's, so what it sees is what is on the wire. */
internal class RawConnection(
    private val fd: Int,
) {
    suspend fun send(count: Int) {
        withContext(Dispatchers.IO) {
            val bytes = ByteArray(count) { 7 }
            bytes.usePinned { pinned ->
                val sent = send(fd, pinned.addressOf(0), bytes.size.convert(), 0)
                check(sent.toInt() == bytes.size) { "send() wrote $sent of ${bytes.size}: errno $errno" }
            }
        }
    }

    /**
     * Returns once every byte sent was acknowledged by the other kernel, which then holds it in its receive queue: this side's
     * bytes have arrived, whether or not anybody reads them. A condition, not a delay: the queue is asked until it is empty.
     */
    suspend fun awaitArrived() {
        withTimeout(RAW_HANG_GUARD) { while (unackedBytes(fd) > 0) delay(1.milliseconds) }
    }

    /** Reads until the connection ends (a FIN or a reset), however long that takes; the caller bounds it. */
    suspend fun readUntilEnd(): RawSeen = withContext(Dispatchers.IO) { readBlocking() }

    private fun readBlocking(): RawSeen {
        var total = 0
        val into = ByteArray(1 shl 14)
        while (true) {
            val n = into.usePinned { recv(fd, it.addressOf(0), into.size.convert(), 0) }.toLong()
            when {
                n > 0 -> total += n.toInt()
                n == 0L -> return RawSeen(total, RawEnd.Fin)
                errno == ECONNRESET -> return RawSeen(total, RawEnd.Reset)
                else -> error("recv failed: errno $errno")
            }
        }
    }

    /**
     * Whether the connection has been torn down (a reset reached this side), asked of the kernel with no events wanted: an error
     * or a hang-up is always reported. A FIN alone is neither. Waits at most [within] (zero: just look).
     */
    suspend fun tornDown(within: Duration = Duration.ZERO): Boolean =
        withContext(Dispatchers.IO) {
            memScoped {
                val watched = alloc<pollfd>()
                watched.fd = fd
                watched.events = 0
                watched.revents = 0
                val ready = platform.posix.poll(watched.ptr, 1.convert(), within.inWholeMilliseconds.toInt())
                ready > 0 && (watched.revents.toInt() and (POLLERR or POLLHUP)) != 0
            }
        }

    /**
     * Whether a reset reached this side, asked of the kernel's socket error (`SO_ERROR`, which a reset sets to ECONNRESET) with
     * nothing read: a FIN alone sets none. Waits at most [within] for it, a condition asked again every millisecond, not a delay
     * (zero: just look). Where [tornDown] relies on `poll` reporting an error with no events asked, which Darwin does not.
     */
    suspend fun resetSeen(within: Duration = Duration.ZERO): Boolean =
        withTimeoutOrNull(within.coerceAtLeast(1.milliseconds)) {
            while (!socketErrorIsReset()) delay(1.milliseconds)
            true
        } ?: false

    private fun socketErrorIsReset(): Boolean =
        memScoped {
            val error = alloc<kotlinx.cinterop.IntVar>()
            val length = alloc<socklen_tVar>()
            length.value = sizeOf<kotlinx.cinterop.IntVar>().convert()
            check(platform.posix.getsockopt(fd, SOL_SOCKET, platform.posix.SO_ERROR, error.ptr, length.ptr) == 0) {
                "getsockopt(SO_ERROR) failed: errno $errno"
            }
            error.value == ECONNRESET
        }

    fun close() {
        platform.posix.close(fd)
    }
}

/** A bare listening TCP socket on 127.0.0.1 that lets the kernel complete connects before anybody accepts. */
internal class RawListener private constructor(
    private val fd: Int,
    val port: Int,
) {
    /** Accepts one connection already waiting (or waits for it). */
    suspend fun accept(): RawConnection =
        withContext(Dispatchers.IO) {
            val accepted = accept(fd, null, null)
            check(accepted >= 0) { "accept failed: errno $errno" }
            RawConnection(accepted)
        }

    fun close() {
        platform.posix.close(fd)
    }

    companion object {
        fun open(backlog: Int = 128): RawListener {
            val fd = socket(AF_INET, SOCK_STREAM, 0)
            check(fd >= 0) { "socket failed: errno $errno" }
            val port =
                memScoped {
                    val address = alloc<sockaddr_in>()
                    memset(address.ptr, 0, sizeOf<sockaddr_in>().convert())
                    address.sin_family = AF_INET.convert()
                    address.sin_addr.s_addr = LOOPBACK
                    check(bind(fd, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0) { "bind failed: errno $errno" }
                    check(listen(fd, backlog) == 0) { "listen failed: errno $errno" }
                    val length = alloc<socklen_tVar>()
                    length.value = sizeOf<sockaddr_in>().convert()
                    check(getsockname(fd, address.ptr.reinterpret(), length.ptr) == 0) { "getsockname failed" }
                    val network = address.sin_port.toInt()
                    ((network and 0xFF) shl 8) or ((network shr 8) and 0xFF)
                }
            return RawListener(fd, port)
        }
    }
}

/** A raw peer connecting to 127.0.0.1:[port], where this library listens. */
internal suspend fun connectRawPeer(port: Int): RawConnection =
    withContext(Dispatchers.IO) {
        val fd = socket(AF_INET, SOCK_STREAM, 0)
        check(fd >= 0) { "socket failed: errno $errno" }
        val connected =
            memScoped {
                val address = alloc<sockaddr_in>()
                memset(address.ptr, 0, sizeOf<sockaddr_in>().convert())
                address.sin_family = AF_INET.convert()
                address.sin_port = (((port and 0xFF) shl 8) or ((port shr 8) and 0xFF)).convert()
                address.sin_addr.s_addr = LOOPBACK
                connect(fd, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert())
            }
        check(connected == 0) { "connect to $port failed: errno $errno" }
        RawConnection(fd)
    }

/** Bytes this side sent that the other kernel has not acknowledged yet: `SIOCOUTQ` on Linux, `SO_NWRITE` on Darwin. */
private fun unackedBytes(fd: Int): Int =
    memScoped {
        val queued = alloc<kotlinx.cinterop.IntVar>()
        if (Platform.osFamily == OsFamily.LINUX) {
            check(platform.posix.ioctl(fd, SIOCOUTQ.convert(), queued.ptr) == 0) { "ioctl(SIOCOUTQ) failed: errno $errno" }
        } else {
            val length = alloc<socklen_tVar>()
            length.value = sizeOf<kotlinx.cinterop.IntVar>().convert()
            check(
                platform.posix.getsockopt(fd, SOL_SOCKET, SO_NWRITE, queued.ptr, length.ptr) == 0,
            ) { "getsockopt(SO_NWRITE) failed: errno $errno" }
        }
        queued.value
    }

private const val LOOPBACK = 0x0100007Fu // 127.0.0.1, little-endian host
private const val SIOCOUTQ = 0x5411 // linux/sockios.h
private const val SO_NWRITE = 0x1024 // sys/socket.h on Darwin

internal val RAW_HANG_GUARD = 60.seconds
