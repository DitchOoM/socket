@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.socket.nio.seat

import com.ditchoom.socket.AttemptVerdict
import com.ditchoom.socket.ClientToServerSocket
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.candidatesFor
import com.ditchoom.socket.connectRace
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.nio.util.openSocketChannel
import com.ditchoom.socket.offTheAndroidMainThread
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel

/** Which JVM TCP transport `allocate()` builds. Internal: tests and benchmarks choose; callers never see it. */
internal enum class JvmTcpTransport {
    /** NIO2 asynchronous channels where the runtime has them, else the per-socket selector loops. */
    Default,

    /** Non-blocking NIO seated on the shared owned loops ([TcpSeat]). */
    OwnedLoop,
}

/**
 * `-Dsocket.jvm.tcp=loop` picks [JvmTcpTransport.OwnedLoop], read at each `allocate()`, so a test of another module
 * (which cannot see this internal) chooses it with the system property.
 */
internal var jvmTcpTransport: JvmTcpTransport
    get() = if (System.getProperty(TRANSPORT_PROPERTY) == "loop") JvmTcpTransport.OwnedLoop else JvmTcpTransport.Default
    set(value) {
        when (value) {
            JvmTcpTransport.OwnedLoop -> System.setProperty(TRANSPORT_PROPERTY, "loop")
            JvmTcpTransport.Default -> System.clearProperty(TRANSPORT_PROPERTY)
        }
    }

private const val TRANSPORT_PROPERTY = "socket.jvm.tcp"

/** The client side, connected through a seat on the next shared loop. */
internal class SeatClientToServerSocket(
    config: TransportConfig,
) : SeatClientSocket(config),
    ClientToServerSocket {
    override suspend fun open(
        port: Int,
        hostname: String?,
    ) = offTheAndroidMainThread { connect(port, hostname) }

    private suspend fun connect(
        port: Int,
        hostname: String?,
    ) {
        val timeout = config.connectTimeout
        val host = hostname ?: "localhost"
        val won =
            connectRace(
                candidates = config.nameResolution.candidatesFor(host),
                pacing = config.connectPacing,
                verdict = AttemptVerdict::of,
                close = {
                    it.close()
                    it.channel.close()
                },
            ) { candidate ->
                val channel = openSocketChannel()
                channel.configureBlocking(false)
                val attempt = TcpSeat(channel, TcpSeat.loops.next(), chunks())
                try {
                    withTimeout(timeout) { attempt.connect(InetSocketAddress(InetAddress.getByName(candidate.ip), port)) }
                    attempt
                } catch (e: Throwable) {
                    attempt.close()
                    channel.close()
                    throw e
                }
            }
        seated(won)
        try {
            applySocketOptions(config.io)
            config.tls?.let { initTls(hostname, port, it, timeout) }
        } catch (e: Throwable) {
            won.close()
            won.channel.close()
            throw e
        }
    }
}

/** The server side of an accepted connection, seated on the next shared loop. */
internal class SeatServerToClientSocket(
    channel: SocketChannel,
    config: TransportConfig,
) : SeatClientSocket(config) {
    init {
        channel.configureBlocking(false)
        seated(TcpSeat(channel, TcpSeat.loops.next(), chunks()))
    }
}
