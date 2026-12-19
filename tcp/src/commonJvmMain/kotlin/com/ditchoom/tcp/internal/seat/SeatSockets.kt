@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.io.InternalIoApi
import com.ditchoom.tcp.JvmServerTls
import com.ditchoom.tcp.JvmTlsHandler
import com.ditchoom.tcp.TlsSide
import com.ditchoom.tcp.internal.nio.util.openSocketChannel
import com.ditchoom.tcp.nio.applyTcpOptions
import com.ditchoom.tcp.offTheAndroidMainThread
import com.ditchoom.tcp.wrapJvmException
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.TcpClientConnection
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.candidatesFor
import com.ditchoom.transport.connectRace
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.SocketChannel
import kotlin.time.Duration

/** The client side, connected through a seat on the next shared loop. */
internal class SeatTcpClientConnection(
    config: TransportConfig,
) : SeatTcpConnection(config),
    TcpClientConnection {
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
                val attempt =
                    TcpSeat(
                        channel,
                        TcpSeat.loops.next(),
                        unsentLimitOf(channel, scopedReads),
                        if (config.tls == null) plainChunks() else tlsChunks(),
                    )
                try {
                    withTimeout(timeout) { attempt.connect(InetSocketAddress(InetAddress.getByName(candidate.toString()), port)) }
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
            won.nio.close()
            releaseBuffers()
            // A peer that reset the connection as it was made refuses its options with the system's own words: typed, not raw.
            throw if (e is java.io.IOException) wrapJvmException(e, hostname, port) else e
        }
    }
}

/**
 * The server side of an accepted connection, seated on the next shared loop. Plaintext unless [config] has
 * [TransportConfig.serverTls]; then it carries no application bytes until [acceptTls] completed the handshake.
 */
internal class SeatAcceptedTcpConnection(
    channel: SocketChannel,
    config: TransportConfig,
    adaptiveReads: Boolean = true,
) : SeatTcpConnection(config, adaptiveReads) {
    init {
        channel.configureBlocking(false)
        channel.applyTcpOptions(config.io)
        seated(
            TcpSeat(
                channel,
                TcpSeat.loops.next(),
                unsentLimitOf(channel, scopedReads),
                if (config.serverTls == null) plainChunks() else tlsChunks(),
            ),
        )
    }

    /** Completes the server end of the handshake over [tls]; on a failure the caller closes this socket. */
    suspend fun acceptTls(
        tls: JvmServerTls,
        timeout: Duration,
    ) {
        val handler =
            JvmTlsHandler(
                config = TlsConfig.Default.withApplicationProtocols(tls.config.applicationProtocols),
                hostname = null,
                port = 0,
                rawRead = { room, t -> this.readCiphertext(room, t) },
                rawWrite = { buf, t -> this.rawSocketWrite(buf, t) },
                bufferFactory = config.bufferFactory,
                plaintexts = tlsPlaintexts(),
                partials = tlsPartials(),
                ciphertextBytes = readChunk,
                side = TlsSide.Server(tls),
            )
        try {
            handler.handshake(timeout)
        } catch (e: Throwable) {
            handler.release()
            throw e
        }
        tlsHandler = handler
    }
}
