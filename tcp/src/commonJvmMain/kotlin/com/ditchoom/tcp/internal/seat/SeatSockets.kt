@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.io.InternalIoApi
import com.ditchoom.tcp.JvmServerTls
import com.ditchoom.tcp.JvmTlsHandler
import com.ditchoom.tcp.TlsSide
import com.ditchoom.tcp.WhileDialing
import com.ditchoom.tcp.internal.nio.util.openSocketChannel
import com.ditchoom.tcp.nio.applyTcpOptions
import com.ditchoom.tcp.offTheAndroidMainThread
import com.ditchoom.tcp.wrapJvmException
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.TcpClientConnection
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectRace
import com.ditchoom.transport.endpointsOf
import com.ditchoom.transport.toInetSocketAddress
import kotlinx.coroutines.withTimeout
import java.nio.channels.SocketChannel
import kotlin.time.Duration

/** The client side, connected through a seat on the next shared loop. */
internal class SeatTcpClientConnection(
    config: TransportConfig,
) : SeatTcpConnection(config),
    TcpClientConnection {
    override suspend fun open(to: Dial) = offTheAndroidMainThread { connect(to) }

    private suspend fun connect(to: Dial) {
        val timeout = config.connectTimeout
        val won =
            connectRace(
                candidates = config.nameResolution.endpointsOf(to),
                dialedOf = { Dialed.Endpoint(it, to) },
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
                    withTimeout(
                        timeout,
                    ) { attempt.connect(candidate.toInetSocketAddress(), WhileDialing.To(Dialed.Endpoint(candidate, to))) }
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
            config.tls?.let { initTls(to.identity, to.primaryPort, it, timeout) }
        } catch (e: Throwable) {
            won.close()
            won.nio.close()
            releaseBuffers()
            // A peer that reset the connection as it was made refuses its options with the system's own words: typed, not raw.
            throw if (e is java.io.IOException) wrapJvmException(e, WhileDialing.To(Dialed.Target(to))) else e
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
                side = TlsSide.Server(tls),
                rawRead = { room, t -> this.readCiphertext(room, t) },
                rawWrite = { buf, t -> this.rawSocketWrite(buf, t) },
                bufferFactory = config.bufferFactory,
                plaintexts = tlsPlaintexts(),
                partials = tlsPartials(),
                ciphertextBytes = readChunk,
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
