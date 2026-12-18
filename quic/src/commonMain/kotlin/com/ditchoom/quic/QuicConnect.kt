@file:MustUseReturnValues
@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.quic

import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.call.Interceptors
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.transport.BufferSeat
import com.ditchoom.transport.ConnectRecorder
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.DescriptorBudget
import com.ditchoom.transport.DialOpen
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.OpenCall
import com.ditchoom.transport.OpenKind
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.heldUntilReturned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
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
 * The connection is the caller's to [close][QuicConnection.close], also after it ended by itself (the peer closed it, an error,
 * the idle timeout): it still holds the stream bytes and datagrams nobody read until that call (five unread datagrams kept five
 * pooled buffers per connection). [TransportConfig.connectTimeout] of [config] bounds
 * the whole connect: resolving the name, its setup and every candidate's handshake; past it the connect answers
 * [Unreachable] with [ConnectionFailureReason.Timeout]. The peer may open streams as
 * [QuicOptions.incomingStreams] says: none by default on a client.
 */
@InternalSocketApi
suspend fun QuicConnection.Companion.connect(
    engine: QuicEngine,
    host: String,
    port: Int,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
): Outcome<QuicConnection> = connect(engine, QuicPeer.Named(host, port), alpn, options, config)

/** [connect] to [peer]: a name, or an explicit candidate set for one identity, paced by [TransportConfig.connectPacing]. */
@InternalSocketApi
suspend fun QuicConnection.Companion.connect(
    engine: QuicEngine,
    peer: QuicPeer,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
): Outcome<QuicConnection> {
    val chain = config.interceptorChain
    // No interceptor: the dial itself, with no wrapper and no extra suspension.
    if (chain === Interceptors.None) return connectOnce(engine, peer, alpn, options, config)
    return DialOpen { connectOnce(engine, peer, alpn, options, config).interceptedBy(config) }
        .through(chain, OpenCall(OpenKind.Dial, "quic $peer", ReplaySafety.Safe))
}

/** The connection of a successful dial as [config]'s interceptors see its stream opens. */
private fun Outcome<QuicConnection>.interceptedBy(config: TransportConfig): Outcome<QuicConnection> =
    fold({ Outcome.ok(it.interceptedBy(config)) }, { Outcome.failed(it) })

/** One dial of [peer], as [config]'s observer, if it has one, is told of it. */
private suspend fun connectOnce(
    engine: QuicEngine,
    peer: QuicPeer,
    alpn: Alpn,
    options: QuicOptions,
    config: TransportConfig,
): Outcome<QuicConnection> =
    when (val watch = config.watch) {
        Watch.Off -> engine.connect(peer, options.offering(alpn), config, config.connectTimeout).answer(alpn)
        is Watch.On -> {
            val dial = QuicDial(watch, peer, config)
            dial.answered(
                dial.dialing {
                    heldUntilReturned<QuicConnection, QuicConnect<QuicConnection>>({ it.close() }) { hold ->
                        withContext(dial.recorder) {
                            engine
                                .connect(peer, options.offering(alpn), dial.seated, config.connectTimeout)
                                .also { if (it is QuicConnect.Connected) hold(it.value) }
                        }
                    }
                },
                alpn,
            ) {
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
    block: @IoDsl suspend QuicConnection.() -> R,
): Outcome<R> = connect(engine, QuicPeer.Named(host, port), alpn, options, config, block)

/** [connect]'s block form to [peer]. */
suspend fun <R> QuicConnection.Companion.connect(
    engine: QuicEngine,
    peer: QuicPeer,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    block: @IoDsl suspend QuicConnection.() -> R,
): Outcome<R> {
    val chain = config.interceptorChain
    if (chain === Interceptors.None) return connectOnce(engine, peer, alpn, options, config, block)
    return DialOpen { connectOnce(engine, peer, alpn, options, config) { interceptedBy(config).block() } }
        .through(chain, OpenCall(OpenKind.Dial, "quic $peer", ReplaySafety.Safe))
}

/** [connectOnce]'s block form. */
private suspend fun <R> connectOnce(
    engine: QuicEngine,
    peer: QuicPeer,
    alpn: Alpn,
    options: QuicOptions,
    config: TransportConfig,
    block: @IoDsl suspend QuicConnection.() -> R,
): Outcome<R> =
    when (val watch = config.watch) {
        Watch.Off -> engine.connect(peer, options.offering(alpn), config, config.connectTimeout) { it.block() }.answer(alpn)
        is Watch.On -> {
            val dial = QuicDial(watch, peer, config)
            val answer =
                dial.dialing {
                    withContext(dial.recorder) {
                        engine.connect(peer, options.offering(alpn), dial.seated, config.connectTimeout) {
                            dial.connected(it)
                            it.block()
                        }
                    }
                }
            dial.answered(answer, alpn) {}
        }
    }

/** One observed QUIC connect: its phases go to [recorder], its summary and its end to [watch]'s observer. */
@OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)
private class QuicDial(
    private val watch: Watch.On,
    peer: QuicPeer,
    private val config: TransportConfig,
) {
    val recorder =
        ConnectRecorder(
            watch,
            LinkNames.next("quic"),
            when (peer) {
                is QuicPeer.Named -> peer.port
                is QuicPeer.Candidates -> peer.endpoints.first().port
            },
            tlsFollows = false,
            clocks = config.clocks,
            facts = QuicLinkFacts,
        )

    /** The config the connection is made with: its memory is the connection's own seat when somebody observes [Buffers]. */
    val seated: TransportConfig =
        BufferSeat.of(config.bufferFactory, watch, recorder.at).let { memory ->
            if (memory === config.bufferFactory) config else config.withBufferFactory(memory)
        }

    /** Whether a connection is live: its own end tells its memory; a dial that ends before one is live tells it itself. */
    private sealed interface Phase {
        object Dialing : Phase

        object Live : Phase

        object Over : Phase
    }

    private val phase = AtomicReference<Phase>(Phase.Dialing)

    /** The dial ended with no live connection: what it took from its memory, and did not give back, is told once. */
    private fun over() {
        if (phase.compareAndSet(Phase.Dialing, Phase.Over)) BufferSeat.finish(seated.bufferFactory)
    }

    /** [dial], and if it is cancelled or throws before a connection was live, the dial is [over]. */
    suspend inline fun <T> dialing(dial: () -> T): T =
        try {
            dial()
        } catch (e: Throwable) {
            over()
            throw e
        }

    /** The handshake completed on [connection]: its phase and [QuicConnected]; its path changes and end from now on. */
    fun connected(connection: QuicConnection) {
        phase.compareAndSet(Phase.Dialing, Phase.Live)
        recorder.handshook()
        watch.offer(QuicConnected(connection.handshake, recorder.timing(), recorder.at))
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
        outcome.fold({ }, {
            recorder.failed(it)
            over()
        })
        return outcome
    }
}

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
): Outcome<QuicListener> =
    heldUntilReturned<QuicListener, Outcome<QuicListener>>({ it.close() }) { hold ->
        withContext(config.serveContext()) {
            engine.serve(port, host, tls, options.offering(alpn)).also { if (it is QuicServe.Serving) hold(it.value) }
        }.answer(port).observedBy(config)
    }

/** [bind], then [block] with the listener as its receiver; the listener closes when [block] ends. */
suspend fun <R> QuicListener.Companion.bind(
    engine: QuicEngine,
    port: Int,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicOptions = QuicOptions.Default,
    host: String = ANY_ADDRESS,
    config: TransportConfig = TransportConfig.Default,
    block: @IoDsl suspend QuicListener.() -> R,
): Outcome<R> =
    withContext(
        config.serveContext(),
    ) { engine.serve(port, host, tls, options.offering(alpn)) { it.observedBy(config).block() } }.answer(port)

/** The context a serve runs in: it carries the watch, when there is one, so the server's connections tell their facts to it. */
private fun TransportConfig.serveContext(): CoroutineContext =
    when (val on = watch) {
        Watch.Off -> EmptyCoroutineContext
        is Watch.On -> ServeWatch(on)
    }

/** This listener, telling [config]'s observer, when it has one, of each connection it accepts and how each ended. */
private suspend fun Outcome<QuicListener>.observedBy(config: TransportConfig): Outcome<QuicListener> =
    fold({ Outcome.ok(it.observedBy(config)) }, { Outcome.failed(it) })

/** A bound listener: the process's descriptor limit is raised and checked ([DescriptorBudget]), then [config]'s watch applies. */
private suspend fun QuicListener.observedBy(config: TransportConfig): QuicListener {
    DescriptorBudget.Process.onServerBind(config.descriptorLimit, config.watch, Where.Server(port), QuicLinkFacts)
    return when (val watch = config.watch) {
        Watch.Off -> this
        is Watch.On -> ObservedListener(this, watch, config.slowStep)
    }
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
        val named = connection.name
        val at = if (named is QuicName.Named) named.link else LinkNames.next("quic")
        watch.offer(QuicAccepted(connection.remotePort, at))
        connection.observe(watch, at, slowStep)
    }

    override fun toString(): String = "ObservedListener($listener)"
}

/** How long a connect may take, resolving the name and every candidate's handshake, unless the caller's [TransportConfig.connectTimeout] says otherwise. */
@InternalQuicApi
val DEFAULT_CONNECT_TIMEOUT: Duration = 15.seconds

/** The host a server binds when none is given: both IP families, IPv4 peers at their mapped addresses. */
@InternalQuicApi
const val ANY_ADDRESS: String = "::"

@InternalQuicApi
fun QuicOptions.offering(alpn: Alpn): QuicOptions = copy(applicationProtocols = alpn.protocols)

@InternalQuicApi
@OptIn(InternalSocketApi::class)
fun <T> QuicConnect<T>.answer(alpn: Alpn): Outcome<T> =
    when (this) {
        is QuicConnect.Connected -> Outcome.ok(value)
        is QuicConnect.Refused -> Outcome.failed(QuicRejected(refusal))
        QuicConnect.NameNotFound -> Outcome.failed(Unreachable(ConnectionFailureReason.UnknownHost))
        is QuicConnect.Failed -> Outcome.failed(end.dialFailure(alpn.protocols))
    }

@InternalQuicApi
fun <T> QuicServe<T>.answer(port: Int): Outcome<T> =
    when (this) {
        is QuicServe.Serving -> Outcome.ok(value)
        is QuicServe.Refused -> Outcome.failed(QuicRejected(refusal))
        is QuicServe.Failed -> Outcome.failed(fault.notBound(port))
    }
