@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.io.LateLoops
import com.ditchoom.io.offTheAndroidMainThread
import com.ditchoom.io.within
import com.ditchoom.sansio.Clock
import com.ditchoom.tcp.Arrival
import com.ditchoom.tcp.JsseServerName
import com.ditchoom.tcp.JvmServerTls
import com.ditchoom.tcp.JvmTlsHandler
import com.ditchoom.tcp.SocketClaim
import com.ditchoom.tcp.TcpClientEngine
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsSide
import com.ditchoom.tcp.WhileDialing
import com.ditchoom.tcp.closedWhileOpening
import com.ditchoom.tcp.connectTimedOut
import com.ditchoom.tcp.dialing
import com.ditchoom.tcp.handedOver
import com.ditchoom.tcp.internal.nio.util.openSocketChannel
import com.ditchoom.tcp.nio.AcceptedOptions
import com.ditchoom.tcp.nio.applyNoDelay
import com.ditchoom.tcp.nio.applyToAccepted
import com.ditchoom.tcp.preparedToOpen
import com.ditchoom.tcp.wrapJvmException
import com.ditchoom.transport.AttemptVerdict
import com.ditchoom.transport.DialTransport
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.admitWithin
import com.ditchoom.transport.asThisDeviceSays
import com.ditchoom.transport.connectRace
import com.ditchoom.transport.endpointsOf
import com.ditchoom.transport.toInetSocketAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.withContext
import java.nio.channels.SocketChannel
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** The client side, connected through a seat on the next shared loop. */
internal class SeatTcpClientConnection(
    config: TcpConfig,
    private val binding: NetworkBinding,
) : SeatTcpConnection(config),
    TcpClientEngine {
    override suspend fun open(to: Dial) = offTheAndroidMainThread { asThisDeviceSays { connect(to) } }

    private suspend fun connect(to: Dial) {
        preparedToOpen(WhileDialing.Not(SocketOperation.Open))
        // A name the TLS library cannot hold the certificate to ends the connect here: nothing is resolved or dialled for it.
        config.tls?.let { JsseServerName.requireTaken(to.identity, it.certificateCheck) }
        val timeout = config.connectTimeout
        val startedAt = config.clocks.monotonic.now()
        claim.dialing(::letGoOfSeat) {
            val won =
                connectRace(
                    candidates = config.transport.endpointsOf(to),
                    dialedOf = { Dialed.Endpoint(it, to) },
                    pacing = config.connectPacing,
                    verdict = AttemptVerdict::of,
                    close = { it.closedNow(config.clocks.monotonic) },
                ) { candidate ->
                    config.transport.admitWithin(candidate, to, DialTransport.Stream)
                    val dialed = Dialed.Endpoint(candidate, to)
                    val channel = openSocketChannel()
                    val attempt =
                        try {
                            channel.configureBlocking(false)
                            channel.putOn(binding, dialed)
                            TcpSeat(
                                channel,
                                TcpSeat.loops.next { throw wrapJvmException(it, WhileDialing.To(dialed)) },
                                unsentLimitOf(channel, scopedReads),
                                copies = config.bufferFactory,
                                chunks = if (config.tls == null) plainChunks() else tlsChunks(),
                            )
                        } catch (e: Throwable) {
                            // No seat has it yet: nobody else would close it.
                            channel.close()
                            throw e
                        }
                    try {
                        channel.applyNoDelay()
                        config.clocks.monotonic.within(timeout, { throw connectTimedOut(timeout, dialed) }) {
                            attempt.connect(candidate.toInetSocketAddress(), WhileDialing.To(dialed))
                        }
                        attempt
                    } catch (e: Throwable) {
                        attempt.closedNow(config.clocks.monotonic)
                        throw e
                    }
                }
            // With no wait in between: a socket the dial won is the connection's, or closed here.
            if (seated(won) == SocketClaim.Given.TooLate) {
                won.closedNow(config.clocks.monotonic)
                throw closedWhileOpening(SocketOperation.Connect)
            }
        }
        try {
            applySocketOptions(config.options)
            config.tls?.let { tls ->
                // The handshake, as a whole, fits under what is left of the dial's budget: that is its
                // one bound, and no read of it has a timeout of its own.
                val elapsed = config.clocks.monotonic.now()
                val remaining = timeout - (elapsed.raw - startedAt.raw).nanoseconds
                config.clocks.monotonic.within(remaining, { throw connectTimedOut(timeout, Dialed.Target(to)) }) {
                    initTls(to.identity, to.primaryPort, tls, Duration.INFINITE)
                }
            }
            claim.handedOver(SocketOperation.Connect)
        } catch (e: Throwable) {
            seat.closedNow(config.clocks.monotonic)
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
                TcpSeat.loops.next { throw wrapJvmException(it, WhileDialing.Not(SocketOperation.Accept)) },
                unsentLimitOf(channel, scopedReads),
                copies = config.bufferFactory,
                chunks = if (config.serverTls == null) plainChunks() else tlsChunks(),
            ),
        )
    }

    /**
     * Completes the server end of the handshake over [tls]; on a failure the caller closes this socket. No bound of its own: the
     * listener's one bound for the whole handshake (`handshakenFlow`, on the config's clock) ends it, as the client's dial does,
     * and no read of it has a timeout of its own.
     */
    suspend fun acceptTls(
        tls: JvmServerTls,
        arrival: Arrival = Arrival.Unwatched,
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
                answerWithin = writePolicy.toDuration(),
                onCut = ::cutLink,
                clock = config.clocks.monotonic,
            )
        try {
            handler.handshake(Duration.INFINITE, arrival)
        } catch (e: Throwable) {
            handler.release()
            throw e
        }
        tlsHandler = handler
        // A close beside the handshake's end did not see the handler: it is let go here.
        try {
            claim.handedOver(SocketOperation.Accept)
        } catch (e: Throwable) {
            handler.release()
            throw e
        }
    }
}

/**
 * A system call after the connect won (an option, the TLS handshake's socket calls) that failed: not the connect's own failure, so
 * the connect-only rows (EINVAL as a route that prohibits the destination) do not apply. macOS answers EINVAL to an option set on a
 * connection the peer reset at once.
 */
internal fun afterConnectFailure(e: java.io.IOException): TransportException = wrapJvmException(e, WhileDialing.Not(SocketOperation.Open))

/**
 * Closes the seat and its socket, unsent bytes and all: what an open that fails does with what it opened. The socket is closed on the
 * seat's loop thread, after the loop let go of it, like every other step of a channel the loop reads and writes: the JDK holds the channel's
 * state lock across the native calls of a close of a registered, connected channel (the shutdown of its output among them), and a read on the
 * loop takes that lock first, so a caller's thread that is descheduled inside it would hold up every connection of the loop. [closed] runs
 * once it is closed, on the thread that closed it.
 */
internal fun TcpSeat.closeNow(closed: () -> Unit = {}) {
    close()
    val last =
        Runnable {
            try {
                channel.closeNow()
            } finally {
                closed()
            }
        }
    if (onLoopThread()) last.run() else runOnLoop(last)
}

/**
 * As [closeNow], for an open that fails or is cancelled: it returns to its caller with no socket of its own left open, one turn of the loop later.
 * A loop that has not come back within [LateLoops.BOUND] is stuck, and is reported as that ([com.ditchoom.io.LoopStuck]): the caller is not held with
 * it, and the socket closes when the loop goes on.
 */
internal suspend fun TcpSeat.closedNow(clock: Clock) {
    val closed = CompletableDeferred<Unit>()
    closeNow { closed.complete(Unit).let { } }
    withContext(NonCancellable) { clock.within(LateLoops.BOUND, { }) { closed.await() } }
}
