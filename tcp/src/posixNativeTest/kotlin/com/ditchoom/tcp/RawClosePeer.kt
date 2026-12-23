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
import platform.posix.EPIPE
import platform.posix.POLLERR
import platform.posix.POLLHUP
import platform.posix.POLLIN
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.accept
import platform.posix.bind
import platform.posix.connect
import platform.posix.errno
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.memset
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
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
                val sent = send(fd, pinned.addressOf(0), bytes.size.convert(), SEND_FLAGS)
                check(sent.toInt() == bytes.size) { "send() wrote $sent of ${bytes.size}: errno $errno" }
            }
        }
    }

    /**
     * Whether this connection is gone: the stack that held its other end tore it down. States the one fact and covers the two
     * ways a BSD or Linux stack shows it, which differ only in whether our reset got here before we looked:
     *
     *  - The reset already arrived. The connection is closed on this side, with the reset pending as its socket error, and
     *    a send fails at once with EPIPE (the send side is shut) or ECONNRESET. Either is the answer: it is gone.
     *  - The reset has not arrived: the connection is still half-open here (our peer sent its FIN and went), so a send is
     *    accepted, reaches a stack that has no such connection, and is answered by a reset that sets that socket error a moment
     *    later. [within] bounds the wait for it, a condition asked again every millisecond, not a delay.
     *
     * A connection that is alive accepts the byte and answers nothing: this returns false once [within] is out.
     */
    suspend fun isGone(within: Duration): Boolean {
        if (resetSeen()) return true
        return when (sendOneByte()) {
            OneByte.Refused -> true
            OneByte.Taken -> resetSeen(within)
        }
    }

    private enum class OneByte { Taken, Refused }

    /** One byte, as a connection that may be gone gets it: a refusal for a torn-down connection is a value, any other error is not. */
    private suspend fun sendOneByte(): OneByte =
        withContext(Dispatchers.IO) {
            val bytes = ByteArray(1) { 7 }
            val sent = bytes.usePinned { send(fd, it.addressOf(0), 1.convert(), SEND_FLAGS) }.toInt()
            when {
                sent == 1 -> OneByte.Taken
                errno == EPIPE || errno == ECONNRESET -> OneByte.Refused
                else -> error("send() wrote $sent of 1: errno $errno")
            }
        }

    /**
     * Returns once every byte sent was acknowledged by the other kernel, which then holds it in its receive queue: this side's
     * bytes have arrived, whether or not anybody reads them. A condition, not a delay: the queue is asked until it is empty.
     */
    suspend fun awaitArrived() {
        withTimeout(RAW_HANG_GUARD) { while (unackedBytes(fd) > 0) delay(1.milliseconds) }
    }

    /** What the next read brings, at most [atMost] bytes; empty at the end, a reset included. */
    suspend fun receive(atMost: Int): ByteArray =
        withContext(Dispatchers.IO) {
            val into = ByteArray(atMost)
            val n = into.usePinned { recv(fd, it.addressOf(0), atMost.convert(), 0) }.toLong()
            if (n > 0) into.copyOf(n.toInt()) else ByteArray(0)
        }

    /** Sends all of [bytes]; false once the connection takes no more. */
    suspend fun forward(bytes: ByteArray): Boolean =
        withContext(Dispatchers.IO) {
            var at = 0
            bytes.usePinned { pinned ->
                while (at < bytes.size) {
                    val sent = send(fd, pinned.addressOf(at), (bytes.size - at).convert(), SEND_FLAGS).toInt()
                    if (sent <= 0) return@withContext false
                    at += sent
                }
            }
            true
        }

    /** Ends this side's direction with a FIN; the other goes on. */
    fun endOutput() {
        platform.posix.shutdown(fd, platform.posix.SHUT_WR)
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
     * Whether a reset reached this side, asked of the kernel's socket error (`SO_ERROR`, which a reset sets to ECONNRESET, or to
     * EPIPE where the peer's FIN had come first and the stack is Linux) with nothing read: a FIN alone sets none. Waits at most [within] for it, a condition asked again every millisecond, not a delay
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
            // A reset in CLOSE_WAIT (the peer's FIN came first, as after a graceful close) sets EPIPE on Linux, ECONNRESET elsewhere.
            error.value == ECONNRESET || error.value == EPIPE
        }

    private var open = true

    /** Once: the number may be another socket's by a second close. */
    fun close() {
        if (!open) return
        open = false
        platform.posix.close(fd)
    }

    /** Closes with a reset instead of a FIN: the other end sees the connection torn down. */
    fun reset() {
        check(open) { "the socket is closed already" }
        memScoped {
            val abortive = alloc<platform.posix.linger>()
            abortive.l_onoff = 1
            abortive.l_linger = 0
            check(setsockopt(fd, SOL_SOCKET, platform.posix.SO_LINGER, abortive.ptr, sizeOf<platform.posix.linger>().convert()) == 0) {
                "setsockopt(SO_LINGER) failed: errno $errno"
            }
        }
        close()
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
            RawConnection(quiet(accepted))
        }

    /** Returns once a connection waits to be accepted ([awaitQueued]). */
    fun awaitQueued() = awaitQueued(fd)

    fun close() {
        platform.posix.close(fd)
    }

    companion object {
        fun open(backlog: Int = 128): RawListener = open(backlog as Int?)

        /** A loopback port that is bound and, when [backlog] is null, never listens. */
        fun open(backlog: Int?): RawListener {
            val fd = socket(AF_INET, SOCK_STREAM, 0)
            check(fd >= 0) { "socket failed: errno $errno" }
            quiet(fd)
            val port =
                memScoped {
                    val address = alloc<sockaddr_in>()
                    memset(address.ptr, 0, sizeOf<sockaddr_in>().convert())
                    address.sin_family = AF_INET.convert()
                    address.sin_addr.s_addr = LOOPBACK
                    check(bind(fd, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0) { "bind failed: errno $errno" }
                    if (backlog != null) check(listen(fd, backlog) == 0) { "listen failed: errno $errno" }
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

/**
 * Returns once a connection waits in the accept queue of the listening socket [fd]. A connect that returned is no proof of that: the
 * client's side is connected with the listener's SYN-ACK, and the listener queues it with the client's ACK. Until then a listener with a
 * backlog of 0 still answers one more.
 */
internal fun awaitQueued(fd: Int) =
    memScoped {
        val wait = alloc<pollfd>()
        wait.fd = fd
        wait.events = POLLIN.convert()
        check(poll(wait.ptr, 1.convert(), QUEUED_WITHIN_MILLIS) == 1) { "no connection reached the listener's queue" }
    }

private const val QUEUED_WITHIN_MILLIS = 10_000

/** A raw peer connecting to 127.0.0.1:[port], where this library listens. */
internal suspend fun connectRawPeer(port: Int): RawConnection =
    withContext(Dispatchers.IO) {
        val fd = socket(AF_INET, SOCK_STREAM, 0)
        check(fd >= 0) { "socket failed: errno $errno" }
        quiet(fd)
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

/**
 * A write to a connection that is gone must come back as an error, never as the SIGPIPE that ends the process (Kotlin/Native
 * leaves the signal at its default). Linux is told per send ([SEND_FLAGS]); Darwin per socket, here: every raw socket of a test,
 * the accepted ones too, goes through this. Returns [fd].
 */
private fun quiet(fd: Int): Int {
    if (Platform.osFamily != OsFamily.LINUX) {
        memScoped {
            val on = alloc<kotlinx.cinterop.IntVar>()
            on.value = 1
            check(setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, on.ptr, sizeOf<kotlinx.cinterop.IntVar>().convert()) == 0) {
                "setsockopt(SO_NOSIGPIPE) failed: errno $errno"
            }
        }
    }
    return fd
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

internal const val LOOPBACK = 0x0100007Fu // 127.0.0.1, little-endian host
private const val SO_NOSIGPIPE = 0x1022 // sys/socket.h on Darwin
private const val MSG_NOSIGNAL = 0x4000 // bits/socket.h on Linux
private val SEND_FLAGS = if (Platform.osFamily == OsFamily.LINUX) MSG_NOSIGNAL else 0
private const val SIOCOUTQ = 0x5411 // linux/sockios.h
private const val SO_NWRITE = 0x1024 // sys/socket.h on Darwin

internal val RAW_HANG_GUARD = 60.seconds
