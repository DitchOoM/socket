@file:OptIn(InternalSocketLoopApi::class, ExperimentalForeignApi::class)

package com.ditchoom.socket.epoll

import com.ditchoom.socket.AttemptVerdict
import com.ditchoom.socket.ClientToServerSocket
import com.ditchoom.socket.ConnectUnlessClosed
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.TlsHandshake
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.WithinDeadline
import com.ditchoom.socket.candidatesFor
import com.ditchoom.socket.connectRace
import com.ditchoom.socket.handshakeTls
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.mapErrnoToException
import com.ditchoom.socket.nio.seat.ConnectStart
import com.ditchoom.socket.nio.seat.TcpSeat
import com.ditchoom.socket.withSocketTo
import com.ditchoom.socket.withinDeadline
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.reinterpret
import platform.posix.EINPROGRESS
import platform.posix.EINTR
import platform.posix.ETIMEDOUT
import platform.posix.errno
import platform.posix.sockaddr
import platform.posix.socklen_t
import kotlin.time.Duration

/** The client side: the connect race's attempts each wait on the next shared loop, and the winner's seat is the socket's. */
internal class EpollClientSocket(
    config: TransportConfig,
) : EpollSocket(config, LinkState.Unconnected),
    ClientToServerSocket {
    private val connect = ConnectUnlessClosed()

    /** What the TLS handshake settled; set by [open] when the config asks for TLS. */
    var handshake: TlsHandshake? = null
        private set

    override suspend fun open(
        port: Int,
        hostname: String?,
    ) {
        val timeout = config.connectTimeout
        val host = hostname ?: "localhost"
        val tls = config.handshakeTls
        val won =
            connect.unlessClosed {
                connectRace(
                    candidates = config.nameResolution.candidatesFor(host),
                    pacing = config.connectPacing,
                    verdict = AttemptVerdict::of,
                    close = Attempt::close,
                ) { candidate -> attempt(candidate, port, timeout) }
            }
        if (tls == null) return connected(PlainLink(won.channel, won.seat))
        // The connect's seat leaves the loop before TLS's is seated there: one descriptor, one seat.
        won.seat.close()
        val link = TlsLink(won.channel, won.seat.loop, tls, config)
        connected(link)
        try {
            handshake = link.handshake(host, timeout)
        } catch (e: Throwable) {
            closeLink()
            throw e
        }
    }

    private class Attempt(
        val channel: EpollChannel,
        val seat: TcpSeat,
    ) {
        fun close() {
            seat.close()
            channel.closeNow()
        }
    }

    private suspend fun attempt(
        candidate: ResolvedAddress,
        port: Int,
        timeout: Duration,
    ): Attempt {
        // Before the socket: a loop that cannot be made leaves nothing to close.
        val loop = nextLoop()
        lateinit var begun: ConnectStart
        val channel =
            withSocketTo(candidate, port, config.io) { fd, address, length ->
                begun = connectNow(fd, address.reinterpret(), length)
                EpollChannel(fd)
            }
        val attempt = Attempt(channel, TcpSeat(channel, loop, plainChunks(config)))
        try {
            return when (withinDeadline(timeout) { attempt.seat.connect(begun) }) {
                is WithinDeadline.Completed -> attempt
                WithinDeadline.Expired -> throw mapErrnoToException(ETIMEDOUT, "connect")
            }
        } catch (e: Throwable) {
            attempt.close()
            throw e
        }
    }

    /** Starts the connect: whether the kernel finished it at once. One it interrupted goes on like any other. */
    private fun connectNow(
        fd: Int,
        address: CPointer<sockaddr>,
        length: socklen_t,
    ): ConnectStart {
        if (platform.posix.connect(fd, address, length) == 0) return ConnectStart { true }
        val why = errno
        if (why == EINPROGRESS || why == EINTR) return ConnectStart { false }
        throw mapErrnoToException(why, "connect")
    }

    override suspend fun close() {
        connect.close()
        super.close()
    }
}
