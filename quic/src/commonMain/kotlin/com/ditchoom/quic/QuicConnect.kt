@file:MustUseReturnValues
@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.quic

import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import com.ditchoom.transport.ConnectRecorder
import com.ditchoom.transport.ConnectionDsl
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.SocketEvents
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.Untrusted
import com.ditchoom.udp.AddressedDatagramChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Connects to [host]:[port] with [engine], offering [alpn], racing every address the name resolves to (RFC 8305), and answers the
 * connection once its handshake completed, or why there is none, in the leaves a TCP connect answers: [QuicRejected]
 * before any socket opened (an option this platform cannot honour); [Untrusted] (the server's certificate);
 * [NoCommonProtocol] (the server took none of [alpn]); [EarlyDataRefused]; or [Unreachable] (no such name, no route,
 * refused, no answer in time, a handshake that failed). Only a cancellation raises. Suspends, never blocks a thread, and
 * is safe from a main thread.
 *
 * The connection is the caller's to [close][QuicConnection.close]. [TransportConfig.connectTimeout] of [config] bounds
 * the whole connect: resolving the name, its setup and every candidate's handshake; past it the connect answers
 * [Unreachable] with [ConnectionFailureReason.Timeout]. The peer may open streams as
 * [QuicOptions.incomingStreams] says: none by default on a client.
 */
suspend fun QuicConnection.Companion.connect(
    engine: QuicEngine,
    host: String,
    port: Int,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
): Outcome<QuicConnection> = connect(engine, QuicPeer.Named(host, port), alpn, options, config)

/** [connect] to [peer]: a name, or an explicit candidate set for one identity, paced by [TransportConfig.connectPacing]. */
suspend fun QuicConnection.Companion.connect(
    engine: QuicEngine,
    peer: QuicPeer,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
): Outcome<QuicConnection> =
    when (val watch = config.watch) {
        Watch.Off -> engine.connect(peer, options.offering(alpn), config, config.connectTimeout).answer(alpn)
        is Watch.On -> {
            val dial = QuicDial(watch, peer, config)
            dial.answered(withContext(dial.recorder) { engine.connect(peer, options.offering(alpn), config, config.connectTimeout) }, alpn) {
                dial.connected(it)
            }
        }
    }

/**
 * [connect], then [block] with the connection as its receiver. When [block] ends, streams opened in the plain form that
 * are still open are reset with [QuicAbortCodes.writeCut] and stopped with [QuicAbortCodes.leftUnread], and the
 * connection closes: gracefully after a return, at once after a throw (which goes on to the caller). The failure is
 * only the connect's; [block] did not run then. What [block] answers is its own value, never flattened into the result.
 */
suspend fun <R> QuicConnection.Companion.connect(
    engine: QuicEngine,
    host: String,
    port: Int,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    block: @ConnectionDsl suspend QuicConnection.() -> R,
): Outcome<R> = connect(engine, QuicPeer.Named(host, port), alpn, options, config, block)

/** [connect]'s block form to [peer]. */
suspend fun <R> QuicConnection.Companion.connect(
    engine: QuicEngine,
    peer: QuicPeer,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    block: @ConnectionDsl suspend QuicConnection.() -> R,
): Outcome<R> =
    when (val watch = config.watch) {
        Watch.Off -> engine.connect(peer, options.offering(alpn), config, config.connectTimeout) { it.block() }.answer(alpn)
        is Watch.On -> {
            val dial = QuicDial(watch, peer, config)
            val answer =
                withContext(dial.recorder) {
                    engine.connect(peer, options.offering(alpn), config, config.connectTimeout) {
                        dial.connected(it)
                        it.block()
                    }
                }
            dial.answered(answer, alpn) {}
        }
    }

/** One observed QUIC connect: its phases go to [recorder], its summary and its end to [watch]'s observer. */
@OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)
private class QuicDial(
    private val watch: Watch.On,
    peer: QuicPeer,
    private val config: TransportConfig,
) {
    val recorder =
        ConnectRecorder(
            watch.lane,
            LinkNames.next("quic"),
            when (peer) {
                is QuicPeer.Named -> peer.port
                is QuicPeer.Candidates -> peer.endpoints.first().port
            },
            tlsFollows = false,
        )

    /** The handshake completed on [connection]: its phase and [QuicConnected]; its path changes and end from now on. */
    fun connected(connection: QuicConnection) {
        recorder.handshook()
        watch.lane.offer(QuicConnected(connection.handshake, recorder.timing(), recorder.at))
        if (connection is ObservableQuicLink) connection.observe(watch, recorder.at, config.slowStep)
    }

    /** What the connect answered: a failure is told as [com.ditchoom.transport.ConnectFailed]; [onConnected] sees the value. */
    inline fun <T> answered(
        connect: QuicConnect<T>,
        alpn: Alpn,
        onConnected: (T) -> Unit,
    ): Outcome<T> {
        if (connect is QuicConnect.Connected) onConnected(connect.value)
        val outcome = connect.answer(alpn)
        outcome.fold({ }, { recorder.failed(it) })
        return outcome
    }
}

/**
 * Connects to [peer] over [channel], a datagram channel the caller bound and keeps: the QUIC branch of a port it shares
 * with ICE and STUN (`MultiplexedUdpSocket.quic` of `:udp`), for direct peer-to-peer QUIC. One attempt, no race;
 * [serverName] is the identity presented and verified, [timeout] bounds the handshake. The connection never closes
 * [channel] and cannot move off it. GREASE of the fixed bit is off, since a greased first byte lands in the DTLS and
 * STUN ranges (RFC 9443 section 3). A channel carries one QUIC role at a time: while one holds it, this is
 * [QuicRejected] with [QuicRefusal.InUse.Channel].
 */
@ExperimentalDatagramApi
suspend fun QuicConnection.Companion.connect(
    engine: QuicEngine,
    channel: AddressedDatagramChannel,
    peer: QuicEndpoint,
    serverName: String,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    timeout: Duration = DEFAULT_CONNECT_TIMEOUT,
): Outcome<QuicConnection> = engine.connectOver(channel, peer, serverName, options.offering(alpn), timeout).answer(alpn)

/**
 * Binds a QUIC server on [host]:[port] offering [alpn] with the certificate of [tls], and answers the listener, or why
 * nothing is served: [QuicRejected] before any socket opened, [NotBound] when the socket could not be opened. The
 * default host `::` binds both families: IPv4 clients reach it at their mapped addresses. The listener is the caller's
 * to [close][QuicListener.close]. Port 0 takes an ephemeral port; [QuicListener.port] says which. The peer may open
 * streams as [QuicOptions.incomingStreams] says: both kinds by default on a server.
 */
suspend fun QuicListener.Companion.bind(
    engine: QuicEngine,
    port: Int,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicOptions = QuicOptions.Default,
    host: String = ANY_ADDRESS,
    config: TransportConfig = TransportConfig.Default,
): Outcome<QuicListener> = engine.serve(port, host, tls, options.offering(alpn)).answer(port).observedBy(config)

/** [bind], then [block] with the listener as its receiver; the listener closes when [block] ends. */
suspend fun <R> QuicListener.Companion.bind(
    engine: QuicEngine,
    port: Int,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicOptions = QuicOptions.Default,
    host: String = ANY_ADDRESS,
    config: TransportConfig = TransportConfig.Default,
    block: @ConnectionDsl suspend QuicListener.() -> R,
): Outcome<R> = engine.serve(port, host, tls, options.offering(alpn)) { it.observedBy(config).block() }.answer(port)

/** This listener, telling [config]'s observer, when it has one, of each connection it accepts and how each ended. */
private fun Outcome<QuicListener>.observedBy(config: TransportConfig): Outcome<QuicListener> =
    when (config.watch) {
        Watch.Off -> this
        is Watch.On -> fold({ Outcome.ok(it.observedBy(config)) }, { Outcome.failed(it) })
    }

private fun QuicListener.observedBy(config: TransportConfig): QuicListener =
    when (val watch = config.watch) {
        Watch.Off -> this
        is Watch.On -> ObservedListener(this, watch, config.slowStep)
    }

/** A listener whose every accepted connection is told to [watch]'s observer: [com.ditchoom.transport.Accepted], then its end. */
private class ObservedListener(
    private val listener: QuicListener,
    private val watch: Watch.On,
    private val slowStep: SlowStep,
) : QuicListener {
    override val port: Int get() = listener.port

    override suspend fun accept(): QuicAccept = listener.accept().also { if (it is QuicAccept.Accepted) accepted(it.connection) }

    override suspend fun serve(handler: suspend QuicConnection.() -> Unit) =
        listener.serve {
            this@ObservedListener.accepted(this)
            try {
                handler()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // The connection ends for its handler's throw: its observer sees End.Threw, and the listener goes on.
                // One that ended first has had its end told already.
                if (this is ObservableQuicLink) {
                    when (val read = stats()) {
                        is QuicStatsRead.Read -> threw(e, read.stats.bytesReceived, read.stats.bytesSent)
                        QuicStatsRead.Ended -> Unit
                    }
                }
                throw e
            }
        }

    override suspend fun close() = listener.close()

    private fun accepted(connection: QuicConnection) {
        if (connection !is ObservableQuicLink) return
        val at = LinkNames.next("quic")
        watch.lane.offer(SocketEvents.accepted(connection.remotePort, at))
        connection.observe(watch, at, slowStep)
    }

    override fun toString(): String = "ObservedListener($listener)"
}

/**
 * Serves QUIC over [channel], a datagram channel the caller bound and keeps, such as the QUIC branch of a port it shares
 * with ICE and STUN. The listener never closes [channel]. GREASE of the fixed bit is off, and the channel carries one
 * QUIC role at a time, as for [connect] over a channel. Answers as [bind] does.
 */
@ExperimentalDatagramApi
suspend fun QuicListener.Companion.bind(
    engine: QuicEngine,
    channel: AddressedDatagramChannel,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicOptions = QuicOptions.Default,
): Outcome<QuicListener> = engine.serveOver(channel, tls, options.offering(alpn)).answer(channel.localAddress.port)

/** How long a connect may take, resolving the name and every candidate's handshake, unless the caller's [TransportConfig.connectTimeout] says otherwise. */
@InternalQuicApi
val DEFAULT_CONNECT_TIMEOUT: Duration = 15.seconds

/** The host a server binds when none is given: both IP families, IPv4 peers at their mapped addresses. */
@InternalQuicApi
const val ANY_ADDRESS: String = "::"

private fun QuicOptions.offering(alpn: Alpn): QuicOptions = copy(applicationProtocols = alpn.protocols)

@OptIn(InternalSocketApi::class)
private fun <T> QuicConnect<T>.answer(alpn: Alpn): Outcome<T> =
    when (this) {
        is QuicConnect.Connected -> Outcome.ok(value)
        is QuicConnect.Refused -> Outcome.failed(QuicRejected(refusal))
        QuicConnect.NameNotFound -> Outcome.failed(Unreachable(ConnectionFailureReason.UnknownHost))
        is QuicConnect.Failed -> Outcome.failed(end.dialFailure(alpn.protocols))
    }

private fun <T> QuicServe<T>.answer(port: Int): Outcome<T> =
    when (this) {
        is QuicServe.Serving -> Outcome.ok(value)
        is QuicServe.Refused -> Outcome.failed(QuicRejected(refusal))
        is QuicServe.Failed -> Outcome.failed(fault.notBound(port))
    }
