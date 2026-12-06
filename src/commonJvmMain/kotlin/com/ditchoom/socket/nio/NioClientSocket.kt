package com.ditchoom.socket.nio

import com.ditchoom.socket.AttemptVerdict
import com.ditchoom.socket.ClientToServerSocket
import com.ditchoom.socket.SocketIOException
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.candidatesFor
import com.ditchoom.socket.connectRace
import com.ditchoom.socket.handshakeTls
import com.ditchoom.socket.nio.util.aConfigureBlocking
import com.ditchoom.socket.nio.util.connect
import com.ditchoom.socket.nio.util.openSocketChannel
import com.ditchoom.socket.offTheAndroidMainThread
import java.net.InetAddress
import java.net.InetSocketAddress

class NioClientSocket(
    blocking: Boolean = true,
    config: TransportConfig = TransportConfig(),
) : BaseClientSocket(blocking, config),
    ClientToServerSocket {
    /** Connects (and, with TLS, handshakes) off the Android main thread: see [offTheAndroidMainThread]. */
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
        val socketChannel =
            connectRace(
                candidates = config.nameResolution.candidatesFor(host),
                pacing = config.connectPacing,
                verdict = AttemptVerdict::of,
                close = { it.close() },
            ) { candidate ->
                val attempt = openSocketChannel()
                try {
                    attempt.aConfigureBlocking(blocking)
                    val address = InetSocketAddress(InetAddress.getByName(candidate.ip), port)
                    if (!attempt.connect(address, @Suppress("DEPRECATION") selector, timeout)) {
                        throw SocketIOException("Failed to connect client $port $attempt")
                    }
                    attempt
                } catch (e: Throwable) {
                    runCatching { attempt.close() }
                    throw e
                }
            }
        this.socket = socketChannel
        try {
            applySocketOptions(config.io)
            config.handshakeTls?.let { initTls(hostname, port, it, timeout) }
        } catch (e: Throwable) {
            runCatching { socketChannel.close() }
            throw e
        }
    }
}
