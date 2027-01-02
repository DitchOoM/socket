@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.SeatedDescriptor
import com.ditchoom.io.loop.edge.awaitDescriptorClosesEnded
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportConfig
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.posix.IPPROTO_TCP
import platform.posix.POLLOUT
import platform.posix.errno
import platform.posix.getsockopt
import platform.posix.poll
import platform.posix.pollfd

/** An engine that carries TCP on Linux, made directly: a test of one engine, or of a rule both keep, does not depend on the default. */
internal enum class LinuxEngine {
    Epoll,
    Ring,
    ;

    fun client(config: TcpConfig): TcpClientEngine =
        when (this) {
            Epoll -> EpollTcpClientConnection(config, NetworkBinding.DefaultRoute)
            Ring -> LinuxTcpConnection(config)
        }

    fun client(transport: TransportConfig = TransportConfig.Default): TcpClientEngine = client(TcpConfig.client(transport))

    fun listener(config: TcpConfig = TcpConfig.Default): PlatformTcpListener =
        when (this) {
            Epoll -> EpollTcpListener(config)
            Ring -> LinuxTcpListener(config)
        }

    suspend fun connected(
        dial: Dial,
        config: TransportConfig = TransportConfig.Default,
    ): TcpClientEngine = client(config).also { it.open(dial) }
}

/** The answer of [ask] about the connection's own descriptor, whichever engine carries it. */
internal fun <T> TcpEngine.askDescriptor(ask: (fd: Int) -> T): T =
    when (this) {
        is EpollTcpConnection -> withDescriptorOr<Answer<T>>(Answer.Closed) { Answer.Of(ask(it)) }.orThrow()
        is LinuxSocketWrapper -> withDescriptorNow(ask)
        is LinuxTcpConnection -> withDescriptorNow(ask)
        else -> error("not a Linux socket: $this")
    }

private sealed interface Answer<out T> {
    class Of<T>(
        val value: T,
    ) : Answer<T>

    data object Closed : Answer<Nothing>

    fun orThrow(): T =
        when (this) {
            is Of -> value
            Closed -> error("the descriptor is closed")
        }
}

/** Whether the kernel takes more of this connection's bytes now. */
internal fun TcpEngine.takesMoreNow(): Boolean =
    askDescriptor { fd ->
        memScoped {
            val asked = alloc<pollfd>()
            asked.fd = fd
            asked.events = POLLOUT.convert()
            poll(asked.ptr, 1.convert(), 0) == 1
        }
    }

/**
 * Whether the kernel has nothing more to say about this connection's send side: no byte is on its way (every one sent is acknowledged) and
 * the socket takes no more. The sender's room comes only from an acknowledgement, so from here on none arrives until the peer reads: a write
 * that waits for room waits for good, where before it, the peer's delayed acknowledgements and window updates free room in turns.
 */
internal fun TcpEngine.sendSideIsStill(): Boolean =
    !takesMoreNow() &&
        askDescriptor { fd ->
            memScoped {
                val info = allocArray<UIntVar>(TCP_INFO_WORDS)
                val length = alloc<UIntVar>()
                length.value = (TCP_INFO_WORDS * sizeOf<UIntVar>().toInt()).toUInt()
                check(getsockopt(fd, IPPROTO_TCP, TCP_INFO, info, length.ptr) == 0) { "TCP_INFO: errno $errno" }
                info[TCPI_UNACKED] == 0u
            }
        }

/** `struct tcp_info` (linux/tcp.h), in 32-bit words: eight bytes of single-byte fields, then rto, ato, snd_mss, rcv_mss, unacked. */
private const val TCPI_UNACKED = 6
private const val TCP_INFO = 11
private const val TCP_INFO_WORDS = 26

/** Whether a write of this connection waits for the socket. */
internal fun TcpEngine.hasAWriteWaiting(): Boolean =
    when (this) {
        is LinuxTcpConnection -> parkedWriteUserDataForTest() != 0L
        else -> !takesMoreNow()
    }

/** The sockets of the library that are open in this process, on either engine. */
internal object OpenSockets {
    val now: Int get() = IoUringManager.activeSockets + SeatedDescriptor.heldNow

    /** Suspends until every close that began has ended: told by the library. */
    suspend fun awaitClosesEnded() {
        IoUringManager.awaitClosesEnded()
        awaitDescriptorClosesEnded()
    }
}

/** [askDescriptor] of the engine under this connection. */
internal fun <T> TcpConnection.askDescriptor(ask: (fd: Int) -> T): T = engine.askDescriptor(ask)

/** [takesMoreNow] of the engine under this connection. */
internal fun TcpConnection.takesMoreNow(): Boolean = engine.takesMoreNow()

/** [sendSideIsStill] of the engine under this connection. */
internal fun TcpConnection.sendSideIsStill(): Boolean = engine.sendSideIsStill()

/** [hasAWriteWaiting] of the engine under this connection. */
internal fun TcpConnection.hasAWriteWaiting(): Boolean = engine.hasAWriteWaiting()
