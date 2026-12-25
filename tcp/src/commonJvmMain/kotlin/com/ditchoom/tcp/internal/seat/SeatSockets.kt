@file:OptIn(InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.within
import com.ditchoom.tcp.JsseServerName
import com.ditchoom.tcp.JvmServerTls
import com.ditchoom.tcp.JvmTlsHandler
import com.ditchoom.tcp.TcpClientConnection
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsSide
import com.ditchoom.tcp.WhileDialing
import com.ditchoom.tcp.internal.nio.util.openSocketChannel
import com.ditchoom.tcp.nio.AcceptedOptions
import com.ditchoom.tcp.nio.applyNoDelay
import com.ditchoom.tcp.nio.applyToAccepted
import com.ditchoom.tcp.offTheAndroidMainThread
import com.ditchoom.tcp.preparedToOpen
import com.ditchoom.tcp.wrapJvmException
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.DialTransport
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.admitWithin
import com.ditchoom.transport.connectRace
import com.ditchoom.transport.endpointsOf
import com.ditchoom.transport.toInetSocketAddress
import kotlinx.coroutines.CancellationException
import java.nio.channels.SocketChannel
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** The client side, connected through a seat on the next shared loop. */
internal class SeatTcpClientConnection(
    config: TcpConfig,
) : SeatTcpConnection(config),
    TcpClientConnection {
    override suspend fun open(to: Dial) = offTheAndroidMainThread { connect(to) }

    private suspend fun connect(to: Dial) {
        preparedToOpen(WhileDialing.Not(SocketOperation.Open))
        // A name the TLS library cannot hold the certificate to ends the connect here: nothing is resolved or dialled for it.
        config.tls?.let { JsseServerName.requireTaken(to.identity, it.certificateCheck) }
        val timeout = config.connectTimeout
        val startedAt = config.clocks.monotonic.now()
        val won =
            connectRace(
                candidates = config.nameResolution.endpointsOf(to),
                dialedOf = { Dialed.Endpoint(it, to) },
                pacing = config.connectPacing,
                verdict = AttemptVerdict::of,
                close = {
                    it.close()
                    it.nio.close()
                    it.channelClosed()
                },
            ) { candidate ->
                config.transport.admitWithin(candidate, to, DialTransport.Stream)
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
                    channel.applyNoDelay()
                    // A connect that outlasts its bound ends as a cancellation of its own: `dial` reads it as the connect timeout.
                    config.clocks.monotonic.within(timeout, { throw CancellationException("the connect timed out") }) {
                        attempt.connect(candidate.toInetSocketAddress(), WhileDialing.To(Dialed.Endpoint(candidate, to)))
                    }
                    attempt
                } catch (e: Throwable) {
                    attempt.close()
                    channel.close()
                    attempt.channelClosed()
                    throw e
                }
            }
        seated(won)
        try {
            applySocketOptions(config.options)
            config.tls?.let { tls ->
                // The handshake, as a whole, fits under what is left of the dial's budget: that is its
                // one bound, and no read of it has a timeout of its own.
                // An elapsed budget ends as a cancellation of its own, which `dial` reads as the connect timeout, as Apple does.
                val elapsed = config.clocks.monotonic.now()
                val remaining = timeout - (elapsed.raw - startedAt.raw).nanoseconds
                config.clocks.monotonic.within(remaining, { throw CancellationException("the connect timed out") }) {
                    initTls(to.identity, to.primaryPort, tls, Duration.INFINITE)
                }
            }
        } catch (e: Throwable) {
            won.close()
            won.nio.close()
            won.channelClosed()
            releaseBuffers()
            // A peer that reset the connection as it was made refuses its options with the system's own words: typed, not raw.
            throw if (e is java.io.IOException) afterConnectFailure(e) else e
        }
    }
}

/**
 * The server side of an accepted connection, seated on the next shared loop. Plaintext unless [config] has
 * [TcpConfig.serverTls]; then it carries no application bytes until [acceptTls] completed the handshake.
 */
internal class SeatAcceptedTcpConnection(
    channel: SocketChannel,
    config: TcpConfig,
    adaptiveReads: Boolean = true,
) : SeatTcpConnection(config, adaptiveReads) {
    /** What the options came to on arrival: a peer that had already reset leaves them unset, and its reads tell the reset. */
    internal val optionsOnArrival: AcceptedOptions

    init {
        channel.configureBlocking(false)
        optionsOnArrival = channel.applyToAccepted(config.options)
        seated(
            TcpSeat(
                channel,
                TcpSeat.loops.next(),
                unsentLimitOf(channel, scopedReads),
                if (config.serverTls == null) plainChunks() else tlsChunks(),
            ),
        )
    }

    /**
     * Completes the server end of the handshake over [tls]; on a failure the caller closes this socket. No bound of its own: the
     * listener's one bound for the whole handshake (`handshakenFlow`, on the config's clock) ends it, as the client's dial does,
     * and no read of it has a timeout of its own.
     */
    suspend fun acceptTls(tls: JvmServerTls) {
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
                answerWithin = writePolicy.toDuration(),
                onCut = ::cutLink,
                clock = config.clocks.monotonic,
            )
        try {
            handler.handshake(Duration.INFINITE)
        } catch (e: Throwable) {
            handler.release()
            throw e
        }
        tlsHandler = handler
    }
}

/**
 * A system call after the connect won (an option, the TLS handshake's socket calls) that failed: not the connect's own failure, so
 * the connect-only rows (EINVAL as a route that prohibits the destination) do not apply. macOS answers EINVAL to an option set on a
 * connection the peer reset at once.
 */
internal fun afterConnectFailure(e: java.io.IOException): TransportException = wrapJvmException(e, WhileDialing.Not(SocketOperation.Open))
