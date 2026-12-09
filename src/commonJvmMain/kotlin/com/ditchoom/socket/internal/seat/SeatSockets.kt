@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.socket.internal.seat

import com.ditchoom.socket.AttemptVerdict
import com.ditchoom.socket.ClientToServerSocket
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.candidatesFor
import com.ditchoom.socket.connectRace
import com.ditchoom.socket.internal.nio.util.openSocketChannel
import com.ditchoom.socket.loop.InternalSocketLoopApi
import com.ditchoom.socket.offTheAndroidMainThread
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel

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
                    it.nio.close()
                },
            ) { candidate ->
                val channel = openSocketChannel()
                channel.configureBlocking(false)
                val attempt = TcpSeat(channel, TcpSeat.loops.next(), if (config.handshakeTls == null) plainChunks() else tlsChunks())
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
            config.handshakeTls?.let { initTls(hostname, port, it, timeout) }
        } catch (e: Throwable) {
            won.close()
            won.nio.close()
            throw e
        }
    }
}

/** The server side of an accepted connection, seated on the next shared loop. It speaks no TLS, whatever [config] says. */
internal class SeatServerToClientSocket(
    channel: SocketChannel,
    config: TransportConfig,
) : SeatClientSocket(config) {
    init {
        channel.configureBlocking(false)
        seated(TcpSeat(channel, TcpSeat.loops.next(), plainChunks()))
    }
}
