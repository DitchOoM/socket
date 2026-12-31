@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:MustUseReturnValues
@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.quic

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Port
import com.ditchoom.io.Deadline
import com.ditchoom.io.IoDsl
import com.ditchoom.io.heldUntilReturned
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.call.Interceptors
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.transport.BufferSeat
import com.ditchoom.transport.ConnectRecorder
import com.ditchoom.transport.ConnectionArrival
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.DescriptorBudget
import com.ditchoom.transport.DialOpen
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.OpenCall
import com.ditchoom.transport.OpenKind
import com.ditchoom.transport.OpenTarget
import com.ditchoom.transport.OptionRefused
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.mayBind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// QUIC opens on an owner (`ConnectionScope`): `connectQuic` and `bindQuic`, each in three forms. The plain form answers the
// connection or the listener, which ends with the owner (or at once through its own `close()`); the block form on the owner
// runs a block on it and ends it with the block; the block form with no owner makes one for the block.

/**
 * Connects to [to] with [engine], offering [alpn], racing every address its name resolves to (RFC 8305) or the endpoints it gives (paced by [TransportConfig.connectPacing]), and answers the
 * connection once its handshake completed, or why there is none, in the leaves a TCP connect answers: [QuicRejected]
 * before the attempt sends a handshake (an option or identity this platform cannot use), [Untrusted] (the server's certificate),
 * [NoCommonProtocol] (the server took none of [alpn]); [EarlyDataRefused]; [com.ditchoom.transport.ScopeEnded] (this owner
 * began to end, so nothing was dialled); or [NotOpened] (no such name, no route, refused, no answer in time, a handshake that
 * failed). Only a cancellation raises. Suspends, never blocks a thread, and is safe from a main thread.
 *
 * The connection belongs to this owner: it ends with the owner's shutdown, or at once through [QuicConnection.close], and a
 * connection that ended by itself (the peer closed it, an error, the idle timeout) leaves the owner too. [onThrow] is what
 * a throw out of one of its stream blocks cuts, unless the block says otherwise. [TransportConfig.connectTimeout] of
 * [config] bounds the whole connect: resolving the name, its setup and every candidate's handshake; past it the connect
 * answers [NotOpened] with [TransportFailure.Timeout][com.ditchoom.transport.TransportFailure.Timeout]. The peer may open streams as [QuicOptions.incomingStreams] says:
 * none by default on a client.
 */
suspend fun ConnectionScope.connectQuic(
    engine: QuicEngine,
    to: Dial,
    alpn: Alpn,
    options: QuicClientOptions = QuicClientOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<QuicConnection, NotOpened> {
    // Before anything is dialled: no name is resolved, no socket opened, no interceptor asked.
    refusal()?.let { return Outcome.failed(it) }
    val dialled = dial(engine, to, alpn, options, config)
    return dialled.fold({ connection -> takenOnto(connection, onThrow) }, { Outcome.failed(it) })
}

/**
 * [connectQuic] on this owner, then [block] with the connection as its receiver. When [block] ends, streams opened in the plain
 * form that are still open are reset with [QuicAbortCodes.writeCut] and stopped with [QuicAbortCodes.leftUnread], and the
 * connection closes: gracefully after a return or a cancellation, as [onThrow] says after a throw (which goes on to the
 * caller). The failure is only the connect's; [block] did not run then. What [block] answers is its own value, never flattened
 * into the result.
 */
suspend fun <R> ConnectionScope.connectQuic(
    engine: QuicEngine,
    to: Dial,
    alpn: Alpn,
    options: QuicClientOptions = QuicClientOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend QuicConnection.() -> R,
): Outcome<R, NotOpened> =
    connectQuic(engine, to, alpn, options, config, onThrow).fold(
        { connection -> Outcome.ok(connection.ran(onThrow, block)) },
        { Outcome.failed(it) },
    )

/**
 * [connectQuic] with an owner of its own for [block]: the connection, and anything else [block] opens on it, ends when [block]
 * does. The owner's [config] and [onThrow] are the connect's.
 */

suspend fun <R> connectQuic(
    engine: QuicEngine,
    to: Dial,
    alpn: Alpn,
    options: QuicClientOptions = QuicClientOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend QuicConnection.() -> R,
): Outcome<R, NotOpened> = connectionScope(config, onThrow) { connectQuic(engine, to, alpn, options, config, onThrow, block) }

/** How a connection's block ended. */
private enum class BlockEnding { Returned, Cancelled, Threw }

/**
 * Runs [block] as this connection's block: when it ends, the plain-form streams still open are cut and the connection closes
 * gracefully after a return or a cancellation, and as [onThrow] says after a throw.
 */
private suspend fun <R> QuicConnection.ran(
    onThrow: OnThrow,
    block: @IoDsl suspend QuicConnection.() -> R,
): R {
    var ending = BlockEnding.Cancelled
    try {
        return block().also { ending = BlockEnding.Returned }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        ending = BlockEnding.Threw
        throw t
    } finally {
        withContext(NonCancellable) {
            blockEnded()
            when (ending) {
                BlockEnding.Returned, BlockEnding.Cancelled -> closeForBlock(Shutdown.Graceful())
                BlockEnding.Threw ->
                    when (onThrow) {
                        OnThrow.Cut -> closeAs(Shutdown.Immediate, CloseAsker.App, UnfinishedWhy.Cut)
                        OnThrow.Finish -> closeForBlock(Shutdown.Graceful())
                    }
            }
        }
    }
}

/** The graceful end of a connection whose block is over, or that nobody was given: the application chose no code, so the peer is told NO_ERROR. */
private suspend fun QuicConnection.closeForBlock(how: Shutdown.Graceful = Shutdown.Graceful()): ShutdownReport =
    closeAs(how, CloseAsker.App, UnfinishedWhy.Immediate)

/** One dial of [to], through [config]'s interceptors: the connection with their view of its streams, or why none. */
private suspend fun dial(
    engine: QuicEngine,
    to: Dial,
    alpn: Alpn,
    options: QuicClientOptions,
    config: TransportConfig,
): Outcome<QuicConnection, NotOpened> {
    val chain = config.interceptorChain
    // No interceptor: the dial itself, with no wrapper and no extra suspension.
    if (chain === Interceptors.None) return connectOnce(engine, to, alpn, options, config)
    return object : DialOpen<QuicConnection>(config.releases) {
        override suspend fun open() = connectOnce(engine, to, alpn, options, config).interceptedBy(config, options.abortCodes)

        override suspend fun release(value: QuicConnection) = value.closeForBlock().let { }
    }.through(chain, OpenCall(OpenKind.Dial, OpenTarget.Dialing(to), ReplaySafety.Safe))
}

/** The connection of a successful dial as [config]'s interceptors see its stream opens. */
private fun Outcome<QuicConnection, NotOpened>.interceptedBy(
    config: TransportConfig,
    codes: QuicAbortCodes,
): Outcome<QuicConnection, NotOpened> = fold({ Outcome.ok(it.interceptedBy(config, codes)) }, { Outcome.failed(it) })

/** One dial of [to], as [config]'s observer, if it has one, is told of it. */
private suspend fun connectOnce(
    engine: QuicEngine,
    to: Dial,
    alpn: Alpn,
    options: QuicClientOptions,
    config: TransportConfig,
): Outcome<QuicConnection, NotOpened> =
    when (val watch = config.watch) {
        Watch.Off -> engine.connect(to, options.offering(alpn), config, config.connectTimeout).answer(alpn, Dialed.Target(to))
        is Watch.On -> {
            val dial = QuicDial(watch, to, config)
            dial.answered(
                dial.dialing {
                    heldUntilReturned<QuicConnection, QuicConnect<QuicConnection>>({ val _ = it.closeForBlock() }) { hold ->
                        withContext(dial.recorder) {
                            engine
                                .connect(to, options.offering(alpn), dial.seated, config.connectTimeout)
                                .also { if (it is QuicConnect.Connected) hold(it.value) }
                        }
                    }
                },
                alpn,
                Dialed.Target(to),
            ) {
                dial.connected(it)
            }
        }
    }

/** One observed QUIC connect: its phases go to [recorder], its summary and its end to [watch]'s observer. */
@OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)
private class QuicDial(
    private val watch: Watch.On,
    to: Dial,
    private val config: TransportConfig,
) {
    val recorder =
        ConnectRecorder(
            watch,
            LinkNames.next("quic"),
            to.primaryPort.number,
            tlsFollows = false,
            clocks = config.clocks,
            facts = QuicLinkFacts,
        )

    /** The config the connection is made with: its memory is the connection's own seat when somebody observes [Buffers][com.ditchoom.transport.Buffers]. */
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
        phase.compareAndSet(Phase.Dialing, Phase.Live).let { }
        recorder.handshook()
        watch.offer(QuicConnected(connection.handshake, recorder.timing(), recorder.at))
        if (connection is ObservableQuicLink) connection.observe(watch, recorder.at, config.slowStep)
    }

    /** What the connect answered: a failure is told as [com.ditchoom.transport.ConnectFailed]; [onConnected] sees the value. */
    inline fun <T> answered(
        connect: QuicConnect<T>,
        alpn: Alpn,
        dialed: Dialed,
        onConnected: (T) -> Unit,
    ): Outcome<T, NotOpened> {
        if (connect is QuicConnect.Connected) onConnected(connect.value)
        val outcome = connect.answer(alpn, dialed)
        outcome.fold({ }, {
            recorder.failed(it)
            over()
        })
        return outcome
    }
}

/**
 * Binds a QUIC server at [at] offering [alpn] with the certificate of [tls], and answers the listener, or why
 * nothing is served: [QuicRejected] before any socket opened, [NotBound] when the socket could not be opened,
 * [com.ditchoom.transport.ScopeEnded] when this owner began to end. [BindTo.Ephemeral] binds both families:
 * IPv4 clients reach it at their mapped addresses. The listener and every connection it accepts belong to this owner: its shutdown stops
 * accepting, lets the connections end, and then closes the socket. An ephemeral port is the system's pick; [QuicListener.port] says
 * which. [onThrow] is what a throw out of a connection's handler or stream block cuts, unless its owner or the block says otherwise. The server
 * refuses 0-RTT; the form that takes [EarlyData.Accepted] accepts it. The peer may open streams as [QuicOptions.incomingStreams] says: both kinds by default on a server.
 */
suspend fun ConnectionScope.bindQuic(
    engine: QuicEngine,
    at: BindTo,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<QuicListener<QuicConnection>, NotBound> =
    bound(at, config, onThrow) { engine.serve(at, tls, options.serving(alpn, EarlyDataRule.Refused), config) }

/**
 * [bindQuic], accepting 0-RTT: [early] says so, and every connection of the listener is an [EarlyQuicConnection]. Read [EarlyData.Accepted] first:
 * what a client sends in 0-RTT data can be a replay.
 */
suspend fun ConnectionScope.bindQuic(
    engine: QuicEngine,
    at: BindTo,
    alpn: Alpn,
    tls: QuicTlsConfig,
    early: EarlyData.Accepted,
    options: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<QuicListener<EarlyQuicConnection>, NotBound> =
    bound(at, config, onThrow) { engine.serveEarly(at, tls, options.serving(alpn, early.rule), config) }

/** What a server's options are once its bind was called: what it offers, and whether it accepts 0-RTT, both the bind's to say. */
private fun QuicServerOptions.serving(
    alpn: Alpn,
    early: EarlyDataRule,
): QuicServerOptions = offering(alpn).withEarlyDataRule(early)

/** The rule an [EarlyData.Accepted] is. */
@InternalQuicApi
val EarlyData.Accepted.rule: EarlyDataRule get() = EarlyDataRule.Accepted

/** The listener [serve] answers, observed and on this owner, or why there is none. */
private suspend fun <C : QuicConnection> ConnectionScope.bound(
    at: BindTo,
    config: TransportConfig,
    onThrow: OnThrow,
    serve: suspend () -> QuicServe<QuicListener<C>>,
): Outcome<QuicListener<C>, NotBound> {
    refusal()?.let { return Outcome.failed(it) }
    config.mayBind(at).fold({ }, { return Outcome.failed(it) })
    return heldUntilReturned<QuicListener<C>, Outcome<QuicListener<C>, NotBound>>({ it.closeAll() }) { hold ->
        val bound = withContext(config.serveContext()) { serve().also { if (it is QuicServe.Serving) hold(it.value) } }.answer(at)
        bound.fold({ listener ->
            listener.observedOrClosed(at) { it.observedBy(config) }.fold({ listenedOn(it, onThrow, config.watch) }, { Outcome.failed(it) })
        }, { Outcome.failed(it) })
    }
}

/**
 * [bindQuic] on this owner, then [block] with the listener as its receiver; the listener stops accepting when [block] ends,
 * and closes with the owner.
 */
suspend fun <R> ConnectionScope.bindQuic(
    engine: QuicEngine,
    at: BindTo,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend QuicListener<QuicConnection>.() -> R,
): Outcome<R, NotBound> =
    bindQuic(engine, at, alpn, tls, options, config, onThrow).fold({
        Outcome.ok(it.ran(block))
    }, { Outcome.failed(it) })

/** [bindQuic] with an owner of its own for [block]: the listener, its connections and its socket end when [block] does. */
suspend fun <R> bindQuic(
    engine: QuicEngine,
    at: BindTo,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend QuicListener<QuicConnection>.() -> R,
): Outcome<R, NotBound> = connectionScope(config, onThrow) { bindQuic(engine, at, alpn, tls, options, config, onThrow, block) }

/**
 * [bindQuic] accepting 0-RTT on this owner, then [block] with the listener as its receiver; the listener stops accepting when [block] ends,
 * and closes with the owner.
 */
suspend fun <R> ConnectionScope.bindQuic(
    engine: QuicEngine,
    at: BindTo,
    alpn: Alpn,
    tls: QuicTlsConfig,
    early: EarlyData.Accepted,
    options: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend QuicListener<EarlyQuicConnection>.() -> R,
): Outcome<R, NotBound> =
    bindQuic(engine, at, alpn, tls, early, options, config, onThrow).fold({
        Outcome.ok(it.ran(block))
    }, { Outcome.failed(it) })

/** [bindQuic] accepting 0-RTT with an owner of its own for [block]: the listener, its connections and its socket end when [block] does. */
suspend fun <R> bindQuic(
    engine: QuicEngine,
    at: BindTo,
    alpn: Alpn,
    tls: QuicTlsConfig,
    early: EarlyData.Accepted,
    options: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend QuicListener<EarlyQuicConnection>.() -> R,
): Outcome<R, NotBound> = connectionScope(config, onThrow) { bindQuic(engine, at, alpn, tls, early, options, config, onThrow, block) }

/** Runs [block] on this listener, which stops accepting when it ends. */
private suspend fun <C : QuicConnection, R> QuicListener<C>.ran(block: @IoDsl suspend QuicListener<C>.() -> R): R =
    try {
        block()
    } finally {
        withContext(NonCancellable) { stopAccepting() }
    }

/** The context a serve runs in: it carries the watch, when there is one, so the server's connections tell their facts to it. */
private fun TransportConfig.serveContext(): CoroutineContext =
    when (val on = watch) {
        Watch.Off -> EmptyCoroutineContext
        is Watch.On -> ServeWatch(on)
    }

/**
 * [observe] of the bound [this] (the process's descriptor report, which tells the observer): a first report that throws closes the
 * listener and answers [NotBound], as the TCP bind does. The old code already closed the listener on a throw (the held-listener guard of
 * [bindQuic]) and rethrew; this only makes the answer typed. Cancellation is raised as it is, and the held listener is closed by that guard.
 */
internal suspend fun <C : QuicConnection> QuicListener<C>.observedOrClosed(
    at: BindTo,
    observe: suspend (QuicListener<C>) -> QuicListener<C>,
): Outcome<QuicListener<C>, NotBound> =
    try {
        Outcome.ok(observe(this))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        withContext(NonCancellable) { closeAll() }
        Outcome.failed(
            NotBound(
                at,
                IoFault.Unmapped(
                    SocketOperation.Listen,
                    PlatformCode.Jdk(e::class.simpleName ?: "Throwable"),
                    PlatformDetail.Text(e.toString()),
                ),
            ),
        )
    }

/** A bound listener: the process's descriptor limit is raised and checked ([DescriptorBudget]), then [config]'s watch applies. */
private suspend fun <C : QuicConnection> QuicListener<C>.observedBy(config: TransportConfig): QuicListener<C> {
    DescriptorBudget.Process.onServerBind(config.descriptorLimit, config.watch, Where.Server(port.number), QuicLinkFacts)
    return when (val watch = config.watch) {
        Watch.Off -> this
        is Watch.On -> ObservedListener(this, watch, config.slowStep)
    }
}

/** A listener whose every accepted connection is told to [watch]'s observer: [com.ditchoom.transport.Accepted], then its end. */
private class ObservedListener<out C : QuicConnection>(
    private val listener: QuicListener<C>,
    private val watch: Watch.On,
    private val slowStep: SlowStep,
) : QuicListener<C> {
    override val port: Port get() = listener.port

    override suspend fun accept(wait: Deadline): QuicAccept<C> =
        listener.accept(wait).also {
            if (it is QuicAccept.Accepted) accepted(it.connection)
        }

    override suspend fun serve(
        group: (ConnectionArrival) -> ConnectionScope,
        onDrain: suspend C.() -> Unit,
        handler: suspend C.() -> Unit,
    ) = listener.serve(group, onDrain) {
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

    override suspend fun stopAccepting() = listener.stopAccepting()

    override suspend fun closeAll() = listener.closeAll()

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

@InternalQuicApi
fun QuicClientOptions.offering(alpn: Alpn): QuicClientOptions = withApplicationProtocols(alpn.protocols)

@InternalQuicApi
fun QuicServerOptions.offering(alpn: Alpn): QuicServerOptions = withApplicationProtocols(alpn.protocols)

@InternalQuicApi
@OptIn(InternalSocketApi::class)
fun <T> QuicConnect<T>.answer(
    alpn: Alpn,
    dialed: Dialed,
): Outcome<T, NotOpened> =
    when (this) {
        is QuicConnect.Connected -> Outcome.ok(value)
        is QuicConnect.Refused -> Outcome.failed(OptionRefused(QuicRejected(refusal)))
        is QuicConnect.NameNotResolved -> Outcome.failed(NotOpened(why, dialed))
        is QuicConnect.NotAllowed -> Outcome.failed(NotOpened(refusal, refusal.dialed))
        is QuicConnect.NoAllowedNetwork -> Outcome.failed(NotOpened(failure, failure.dialed))
        is QuicConnect.Failed -> Outcome.failed(end.dialFailure(alpn.protocols, dialed, network))
    }

@InternalQuicApi
fun <T> QuicServe<T>.answer(at: BindTo): Outcome<T, NotBound> =
    when (this) {
        is QuicServe.Serving -> Outcome.ok(value)
        is QuicServe.Refused -> Outcome.failed(OptionRefused(QuicRejected(refusal)))
        is QuicServe.Failed -> Outcome.failed(fault.notBound(at))
    }
