@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.loop.uring.Expiry
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.tcp.linux.SSL
import com.ditchoom.tcp.linux.SSL_state_string_long
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.posix.POLLIN
import platform.posix.POLLOUT
import platform.posix.getsockopt
import platform.posix.ioctl
import platform.posix.poll
import platform.posix.pollfd
import kotlin.time.Duration
import kotlin.time.TimeMark

/**
 * What a TLS handshake did while it waited, kept as plain counters (no allocation per wait), and the report it makes when it
 * runs out of time: which side, where the TLS state machine stopped, what it waited for and how each wait ended, then one
 * `poll(2)` of the descriptor with a zero timeout, the kernel's queues and TCP state, and the io_uring loop's own counters.
 *
 * The poll answers the question that separates the causes: a descriptor that IS ready while the handshake waited means the
 * poller lost a wake-up; one that is not means the peer went quiet. Everything here is a best-effort look: no value is read
 * under a lock, and the report never throws. It names no peer address and no host name.
 */
internal class HandshakeWitness(
    private val side: String,
    private val began: TimeMark,
    private val bound: Duration,
) {
    private var waits = 0
    private var ready = 0
    private var timedOut = 0
    private var wanted = "nothing yet"
    private var wantedEvents = POLLIN.toShort()

    /** The handshake is about to wait for the descriptor to be readable or writable ([events]). */
    fun waiting(events: Short) {
        waits++
        wantedEvents = events
        wanted = if (events == POLLOUT.toShort()) "write" else "read"
    }

    /** The wait that [waiting] began ended: [expired] when it timed out, else the descriptor was reported ready. */
    fun ended(expired: Boolean) {
        if (expired) timedOut++ else ready++
    }

    /** The text for the exception of a handshake that ran out of time. */
    fun report(
        ssl: CPointer<SSL>?,
        fd: Int,
    ): String {
        val text =
            "TLS handshake timed out ($side side) after ${began.elapsedNow()} of $bound; ssl state: ${state(ssl)}; " +
                "last waited for $wanted; waits=$waits ready=$ready timedOut=$timedOut; ${descriptorLook(fd, wantedEvents)}; " +
                "poller: ${pollerLook()}"
        FailureDetail.note(text)
        return text
    }

    private fun state(ssl: CPointer<SSL>?): String =
        try {
            if (ssl == null) "no ssl" else SSL_state_string_long(ssl)?.toKString() ?: "unknown"
        } catch (e: Throwable) {
            "unreadable ($e)"
        }

    private fun pollerLook(): String =
        try {
            IoUringManager.diagnosticSnapshot().lines().joinToString(" | ") { it.trim() }
        } catch (e: Throwable) {
            "unreadable ($e)"
        }

    internal companion object {
        /** `poll(2)` of [fd] for [events] with a zero timeout, the kernel's queues, and TCP_INFO: the whole look, one line. */
        fun descriptorLook(
            fd: Int,
            events: Short,
        ): String =
            try {
                memScoped {
                    val entry = alloc<pollfd>()
                    entry.fd = fd
                    entry.events = events
                    entry.revents = 0
                    val polled = poll(entry.ptr, 1.convert(), 0)
                    val revents = entry.revents.toInt()
                    val verdict =
                        when {
                            polled < 0 -> "poll failed"
                            revents != 0 -> "the descriptor IS ready (revents=0x${revents.toString(16)}): the poller lost a wake-up"
                            else -> "the descriptor is NOT ready: the peer went quiet"
                        }
                    "poll(0) of the descriptor: $verdict; ${queues(fd)}; ${tcpInfo(fd)}"
                }
            } catch (e: Throwable) {
                "descriptor unreadable ($e)"
            }

        private fun queues(fd: Int): String =
            memScoped {
                val unread = alloc<IntVar>()
                val unsent = alloc<IntVar>()
                val inq = if (ioctl(fd, SIOCINQ.convert(), unread.ptr) == 0) unread.value.toString() else "?"
                val outq = if (ioctl(fd, SIOCOUTQ.convert(), unsent.ptr) == 0) unsent.value.toString() else "?"
                "unread bytes (SIOCINQ)=$inq unsent bytes (SIOCOUTQ)=$outq"
            }

        /** The leading fields of Linux's `struct tcp_info`, read by offset so no struct layout is compiled in. */
        private fun tcpInfo(fd: Int): String =
            memScoped {
                val info = allocArray<UByteVar>(TCP_INFO_BYTES)
                val length = alloc<UIntVar>()
                length.value = TCP_INFO_BYTES.convert()
                if (getsockopt(fd, IPPROTO_TCP_LEVEL, TCP_INFO_OPTION, info, length.ptr) != 0) return@memScoped "tcp_info unavailable"
                if (length.value < TCP_INFO_READ.toUInt()) return@memScoped "tcp_info short (${length.value} bytes)"

                fun u32(at: Int): Long = (0 until 4).fold(0L) { total, byte -> total or (info[at + byte].toLong() shl (8 * byte)) }
                "tcp state=${info[0]} retransmits=${info[2]} probes=${info[3]} backoff=${info[4]} unacked=${u32(24)} " +
                    "retrans=${u32(36)} msSinceDataSent=${u32(44)} msSinceDataRecv=${u32(52)} msSinceAckRecv=${u32(56)}"
            }

        private const val SIOCINQ = 0x541B
        private const val SIOCOUTQ = 0x5411
        private const val IPPROTO_TCP_LEVEL = 6
        private const val TCP_INFO_OPTION = 11
        private const val TCP_INFO_BYTES = 256
        private const val TCP_INFO_READ = 60
    }
}

/**
 * A test's seam over the handshake's wait for its descriptor. Null in production. A test sets [wait] to answer a wait itself
 * (true: it timed out) without waiting a real bound, and to do what it needs while the handshake is parked, such as sending
 * the byte the poller then "never saw".
 */
internal object HandshakeSeam {
    @kotlin.concurrent.Volatile
    var wait: (suspend (fd: Int, events: Short, until: Expiry) -> Boolean)? = null
}
