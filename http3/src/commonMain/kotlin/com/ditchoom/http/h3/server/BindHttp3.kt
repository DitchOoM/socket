@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    InternalHttpApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)
@file:MustUseReturnValues

package com.ditchoom.http.h3.server

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Responded
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.client.H3
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.underHttp3
import com.ditchoom.http.h3.webtransport.WebTransportTransport
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.routing
import com.ditchoom.http.server.EarlyAnswer
import com.ditchoom.http.server.EarlyRequests
import com.ditchoom.http.server.HttpListener
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.ChosenOwner
import com.ditchoom.quic.EarlyData
import com.ditchoom.quic.EarlyQuicConnection
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.FlowWindow
import com.ditchoom.transport.ConnectionArrival
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Goodbyes
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.servingApart
import com.ditchoom.transport.stoppingAfter
import com.ditchoom.webtransport.WebTransportOffer
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * A bound HTTP/3 server, from [bindHttp3]: the [HttpListener] every HTTP version has, and the form of `serve` that also takes WebTransport
 * sessions. It belongs to the owner it was bound on.
 *
 * [stopAccepting] tells every connection that this server is going away (RFC 9114 section 5.2): a GOAWAY that names the largest possible id, one
 * round trip later a GOAWAY that names the first id the server did not see, from which a request is refused with `H3_REQUEST_REJECTED`. The
 * requests below it run to their end. The connections go on until their owner ends them or the client leaves, and the port stays bound for them.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
@IoDsl
@SubclassOptInRequired(InternalHttpApi::class)
public interface Http3Listener : HttpListener<Http3ServerExchange> {
    /**
     * [serve], also for WebTransport: each session a client asks for comes to [onWebTransport], which accepts or refuses it; one it does neither with is
     * answered 404. It runs on the config's workers, as [handler] does. How many sessions a connection carries, and what they may hold, is
     * [H3ServerSettings.webTransport]'s limits, [com.ditchoom.http.h3.webtransport.WebTransportLimits.Default] when the options name none. The
     * form without [onWebTransport] offers no WebTransport: a client that asks is answered 501.
     */
    public suspend fun serve(
        onWebTransport: suspend (WebTransportOffer) -> Unit,
        group: (ConnectionArrival) -> ConnectionScope = { it.owner },
        handler: @IoDsl suspend Http3ServerExchange.() -> Responded,
    )
}

/**
 * Binds an HTTP/3 (RFC 9114) server at [at] ([BindTo.Ephemeral] takes any free port on both families, read [HttpListener.port]) over QUIC, run by
 * [engine], offering the `h3` ALPN with the certificate of [tls], and answers the server, or why nothing is served, as [bindQuic] does. The
 * server and its connections belong to this owner: its graceful shutdown sends each connection its GOAWAYs, lets the requests in flight finish,
 * closes it, and then closes the socket. [onThrow] is what a throw out of the owner's own block does to a connection; a throw out of a request's
 * handler resets that request alone.
 *
 * What the HTTP/3 layer does is [options]; what the QUIC connections under it do is [quicOptions], to which the server adds what HTTP/3 needs. That is also the
 * window each request's stream begins with, [com.ditchoom.http.server.ServerLimits.unreadBody], unless [quicOptions] has flow control of its own. The
 * server takes no 0-RTT: the form that is given [EarlyRequests] does. It does not serve HTTP/1.1 or HTTP/2, which run on TCP.
 *
 * ```kotlin given="identity: TlsIdentity"
 * connectionScope {
 *     val server = bindHttp3(Quiche, BindTo.anyAddress(Port(443)), QuicTlsConfig.of(identity)).orReturn { return@connectionScope println(it) }
 *     server.serve { respond(Status.NoContent) }
 * }
 * ```
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.bindHttp3(
    engine: QuicEngine,
    at: BindTo,
    tls: QuicTlsConfig,
    options: HttpServerOptions = HttpServerOptions.Default,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<Http3Listener, NotBound> = bindHttp3(engine, at, tls, options.withHttp3(H3ServerSettings.Default), quicOptions, config, onThrow)

/** [bindHttp3] with what HTTP/3 has alone. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.bindHttp3(
    engine: QuicEngine,
    at: BindTo,
    tls: QuicTlsConfig,
    options: Http3ServerOptions,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<Http3Listener, NotBound> =
    bindQuic(engine, at, H3, tls, quicOptions.underHttp3Server(options.shared.limits.unreadBody), config.underHttp3(), onThrow)
        .fold({ Outcome.ok(BoundHttp3(it, group(config, onThrow), config, Http3Told.of(options), NoneEarly)) }, { Outcome.failed(it) })

/**
 * [bindHttp3] on this owner, then [block] with the server as its receiver; the server stops accepting when [block] ends, and its connections and
 * its socket end with the owner. Answers [block]'s value, or why nothing was bound.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> ConnectionScope.bindHttp3(
    engine: QuicEngine,
    at: BindTo,
    tls: QuicTlsConfig,
    options: HttpServerOptions = HttpServerOptions.Default,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend Http3Listener.() -> R,
): Outcome<R, NotBound> {
    val server =
        bindHttp3(engine, at, tls, options.withHttp3(H3ServerSettings.Default), quicOptions, config, onThrow).orReturn {
            return Outcome.failed(it)
        }
    return Outcome.ok(stoppingAfter({ server.stopAccepting() }) { server.block() })
}

/** [bindHttp3] with what HTTP/3 has alone. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> ConnectionScope.bindHttp3(
    engine: QuicEngine,
    at: BindTo,
    tls: QuicTlsConfig,
    options: Http3ServerOptions,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend Http3Listener.() -> R,
): Outcome<R, NotBound> {
    val server = bindHttp3(engine, at, tls, options, quicOptions, config, onThrow).orReturn { return Outcome.failed(it) }
    return Outcome.ok(stoppingAfter({ server.stopAccepting() }) { server.block() })
}

/**
 * [bindHttp3] with an owner of its own for [block]: the server, its connections and its socket end when [block] does.
 *
 * ```kotlin given="identity: TlsIdentity"
 * bindHttp3(Quiche, BindTo.anyAddress(Port(443)), QuicTlsConfig.of(identity)) {
 *     serve(onWebTransport = { offer -> offer.accept { println(awaitEnd()) } }) { respond(Status.NoContent) }
 * }
 * ```
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> bindHttp3(
    engine: QuicEngine,
    at: BindTo,
    tls: QuicTlsConfig,
    options: HttpServerOptions = HttpServerOptions.Default,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend Http3Listener.() -> R,
): Outcome<R, NotBound> =
    connectionScope(config, onThrow) {
        bindHttp3(engine, at, tls, options.withHttp3(H3ServerSettings.Default), quicOptions, config, onThrow, block)
    }

/** [bindHttp3] with what HTTP/3 has alone. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> bindHttp3(
    engine: QuicEngine,
    at: BindTo,
    tls: QuicTlsConfig,
    options: Http3ServerOptions,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend Http3Listener.() -> R,
): Outcome<R, NotBound> = connectionScope(config, onThrow) { bindHttp3(engine, at, tls, options, quicOptions, config, onThrow, block) }

/**
 * [bindHttp3] that takes requests in 0-RTT (RFC 8470, RFC 9114 section 10.9): a returning client's first request can arrive with its handshake, one round
 * trip sooner, and [early] says which of them run at once. What arrives early can be a replay: read [EarlyRequests] first. A WebTransport
 * session always waits for the handshake.
 *
 * ```kotlin given="identity: TlsIdentity"
 * bindHttp3(Quiche, BindTo.anyAddress(Port(443)), QuicTlsConfig.of(identity), EarlyRequests.SafeMethods) {
 *     serve { respond(Status.NoContent) }
 * }
 * ```
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.bindHttp3(
    engine: QuicEngine,
    at: BindTo,
    tls: QuicTlsConfig,
    early: EarlyRequests,
    options: HttpServerOptions = HttpServerOptions.Default,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<Http3Listener, NotBound> =
    bindHttp3(engine, at, tls, early, options.withHttp3(H3ServerSettings.Default), quicOptions, config, onThrow)

/** [bindHttp3] with what HTTP/3 has alone. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.bindHttp3(
    engine: QuicEngine,
    at: BindTo,
    tls: QuicTlsConfig,
    early: EarlyRequests,
    options: Http3ServerOptions,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<Http3Listener, NotBound> =
    bindQuic(
        engine,
        at,
        H3,
        tls,
        EarlyData.Accepted,
        quicOptions.underHttp3Server(options.shared.limits.unreadBody),
        config.underHttp3(),
        onThrow,
    ).fold({ Outcome.ok(BoundHttp3(it, group(config, onThrow), config, Http3Told.of(options), early)) }, { Outcome.failed(it) })

/** [bindHttp3] taking requests in 0-RTT on this owner, then [block] with the server as its receiver; the server stops accepting when [block] ends. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> ConnectionScope.bindHttp3(
    engine: QuicEngine,
    at: BindTo,
    tls: QuicTlsConfig,
    early: EarlyRequests,
    options: HttpServerOptions = HttpServerOptions.Default,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend Http3Listener.() -> R,
): Outcome<R, NotBound> {
    val server =
        bindHttp3(engine, at, tls, early, options.withHttp3(H3ServerSettings.Default), quicOptions, config, onThrow).orReturn {
            return Outcome.failed(it)
        }
    return Outcome.ok(stoppingAfter({ server.stopAccepting() }) { server.block() })
}

/** [bindHttp3] with what HTTP/3 has alone. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> ConnectionScope.bindHttp3(
    engine: QuicEngine,
    at: BindTo,
    tls: QuicTlsConfig,
    early: EarlyRequests,
    options: Http3ServerOptions,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend Http3Listener.() -> R,
): Outcome<R, NotBound> {
    val server = bindHttp3(engine, at, tls, early, options, quicOptions, config, onThrow).orReturn { return Outcome.failed(it) }
    return Outcome.ok(stoppingAfter({ server.stopAccepting() }) { server.block() })
}

/** [bindHttp3] taking requests in 0-RTT, with an owner of its own for [block]: the server, its connections and its socket end when [block] does. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> bindHttp3(
    engine: QuicEngine,
    at: BindTo,
    tls: QuicTlsConfig,
    early: EarlyRequests,
    options: HttpServerOptions = HttpServerOptions.Default,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend Http3Listener.() -> R,
): Outcome<R, NotBound> =
    connectionScope(config, onThrow) {
        bindHttp3(engine, at, tls, early, options.withHttp3(H3ServerSettings.Default), quicOptions, config, onThrow, block)
    }

/** [bindHttp3] with what HTTP/3 has alone. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> bindHttp3(
    engine: QuicEngine,
    at: BindTo,
    tls: QuicTlsConfig,
    early: EarlyRequests,
    options: Http3ServerOptions,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend Http3Listener.() -> R,
): Outcome<R, NotBound> =
    connectionScope(config, onThrow) { bindHttp3(engine, at, tls, early, options, quicOptions, config, onThrow, block) }

/**
 * These options with what an HTTP/3 server needs. Whether it serves WebTransport or a UDP proxy is known only when it serves, and QUIC says in its
 * handshake whether it takes datagrams: so every one does. HTTP/3 itself promises them only when it uses them.
 */
private fun QuicServerOptions.underHttp3Server(unreadBody: ByteCount): QuicServerOptions =
    forHttp3Server(WebTransportTransport.On).let { it.withFlowControl(it.flowControl.withUnreadBody(unreadBody)) }

/**
 * These windows with [unreadBody] as the one a client's request stream begins with, and room for it in the ceilings and in the connection's own window. Each
 * value the app chose is kept, and bounds the ones it did not.
 */
internal fun FlowControl.withUnreadBody(unreadBody: ByteCount): FlowControl {
    val default = FlowControl.Default
    if (initialMaxStreamDataBidiRemote != default.initialMaxStreamDataBidiRemote) return this
    val streamMost = roomFor(unreadBody, maxStreamWindow, default.maxStreamWindow)
    val connectionMost = roomFor(unreadBody, maxConnectionWindow, default.maxConnectionWindow)
    val connection =
        if (initialMaxData == default.initialMaxData) minOf(maxOf(unreadBody, initialMaxData), connectionMost.size) else initialMaxData
    return withInitialMaxStreamDataBidiRemote(minOf(unreadBody, streamMost.size))
        .withMaxStreamWindow(streamMost)
        .withInitialMaxData(connection)
        .withMaxConnectionWindow(connectionMost)
}

private fun roomFor(
    size: ByteCount,
    ceiling: FlowWindow,
    default: FlowWindow,
): FlowWindow = if (ceiling != default || size <= ceiling.size) ceiling else (FlowWindow.of(size) as FlowWindow.Made.Ok).window

/** For a server that takes no 0-RTT, or that was not told what to do with it: nothing runs before the handshake is confirmed. */
internal val NoneEarly: EarlyRequests = EarlyRequests.of { EarlyAnswer.Wait }

/** A bound HTTP/3 server. [members] is its own group: a child of the binding owner, and what [drain] ends. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class BoundHttp3(
    private val listener: QuicListener<QuicConnection>,
    private val members: ConnectionScope,
    private val config: TransportConfig,
    private val options: Http3Told,
    /** What runs before the handshake is confirmed. */
    internal val early: EarlyRequests,
) : Http3Listener {
    /** The connections of the server's own group, and those `group` gave to another owner: a drain says goodbye to the second kind alone. */
    private val ownGoodbyes = Goodbyes()
    private val othersGoodbyes = Goodbyes()
    private val background = CoroutineScope(SupervisorJob() + config.endWork + CoroutineName("h3-server"))

    override val port: Port get() = listener.port

    override suspend fun serve(
        group: (ConnectionArrival) -> ConnectionScope,
        handler: suspend Http3ServerExchange.() -> Responded,
    ) = serve(options.with(options.http3.withWebTransport(WebTransportUse.Off)), { }, group, handler)

    override suspend fun serve(
        onWebTransport: suspend (WebTransportOffer) -> Unit,
        group: (ConnectionArrival) -> ConnectionScope,
        handler: suspend Http3ServerExchange.() -> Responded,
    ) {
        val offering =
            when (options.http3.webTransport) {
                WebTransportUse.Off -> options.with(options.http3.withWebTransport(WebTransportUse.On()))
                is WebTransportUse.On -> options
            }
        serve(offering, onWebTransport, group, handler)
    }

    private suspend fun serve(
        options: Http3Told,
        onWebTransport: suspend (WebTransportOffer) -> Unit,
        group: (ConnectionArrival) -> ConnectionScope,
        handler: suspend Http3ServerExchange.() -> Responded,
    ) {
        val served = options.served(config)
        val own = members
        val ofOwnGroup = ownGoodbyes
        val ofOthers = othersGoodbyes
        val earlyOnes = early
        background.servingApart(stop = { stopAccepting() }) {
            listener.serve(group = { group(ConnectionArrival(it.number, it.at, own)) }) {
                val chosen = currentCoroutineContext()[ChosenOwner]?.owner
                val told = if (chosen == null || chosen === own) ofOwnGroup else ofOthers
                serveHttp3(QuicLink(this, served), served, options, onWebTransport, told, early = earlyOnes, onRequest = handler)
            }
        }
    }

    override suspend fun stopAccepting() {
        listener.stopAccepting()
        coroutineScope {
            launch { ownGoodbyes.sayToAll() }
            othersGoodbyes.sayToAll()
        }
    }

    override suspend fun drain(
        over: Duration,
        each: Shutdown.Graceful,
    ): ShutdownReport {
        listener.stopAccepting()
        // The own group says its goodbyes itself, spread over [over]; a connection of another owner is that owner's to end, and is told now.
        return coroutineScope {
            val told = launch { othersGoodbyes.sayToAll() }
            members.drain(over, each).also { told.join() }
        }
    }

    override fun toString(): String = "Http3Server(port=$port)"
}

/**
 * Serves the HTTP/3 (RFC 9114) server role over ONE QUIC connection — the per-connection counterpart of
 * [bindHttp3], for servers that own the listener themselves, to route each connection by its negotiated
 * ALPN, say, and share one UDP port between HTTP/3 and other QUIC protocols:
 *
 * ```kotlin
 * bindQuic(engine, BindTo.anyAddress(Port(443)), Alpn(Http3Alpn, listOf(ApplicationProtocol("my-proto"))), tls) {
 *     serve {
 *         when (handshake.applicationProtocol) {
 *             Http3Alpn -> serveHttp3(onRequest = { /* … */ })
 *             else -> { /* raw QUIC streams/datagrams */ }
 *         }
 *     }
 * }
 * ```
 *
 * Bootstraps the server control + (optionally) QPACK streams and hands each request stream to [onRequest].
 * HTTP/3 handles every stream the client opens, so the connection is HTTP/3's from here. Returns how the
 * connection ended, once it has and every request handler has returned. Because the caller binds the
 * listener, keep [Http3Alpn] in its [com.ditchoom.quic.Alpn] and let the client open unidirectional streams;
 * with [H3ServerSettings.webTransport] or [H3ServerSettings.udpProxy] on, also turn the listener's datagrams on, or every session and
 * tunnel is refused for want of them.
 * [onWebTransport] answers each WebTransport CONNECT when [H3ServerSettings.webTransport] is on.
 *
 * It takes [waits], [head] and [http3], which a connection that is already there can still be given. How much of a body a client may send that no handler has
 * read is the stream window of your own [QuicServerOptions]: `flowControl`'s `initialMaxStreamDataBidiRemote`.
 *
 * Requests that a client sent in 0-RTT, when the listener takes it, wait for the handshake here; the form that is given [EarlyRequests] says which do not.
 *
 * @throws com.ditchoom.quic.QuicStreamsAlreadyHandledException when another call handles the
 *   connection's streams.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun QuicConnection.serveHttp3(
    connectionOptions: TransportConfig = TransportConfig.Default,
    waits: ServerWaits = ServerWaits.Default,
    head: HeadLimits = HeadLimits.Default,
    http3: H3ServerSettings = H3ServerSettings.Default,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Responded,
): QuicConnectionEnd {
    val told = Http3Told(waits, head, http3)
    val config = told.served(connectionOptions)
    return serveHttp3(QuicLink(this, config), config, told, onWebTransport, onRequest = onRequest)
}

/** [serveHttp3] on a connection of a listener that takes 0-RTT: [early] says which requests that arrived in it run before the handshake is confirmed. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun EarlyQuicConnection.serveHttp3(
    early: EarlyRequests,
    connectionOptions: TransportConfig = TransportConfig.Default,
    waits: ServerWaits = ServerWaits.Default,
    head: HeadLimits = HeadLimits.Default,
    http3: H3ServerSettings = H3ServerSettings.Default,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Responded,
): QuicConnectionEnd {
    val told = Http3Told(waits, head, http3)
    val config = told.served(connectionOptions)
    return serveHttp3(QuicLink(this, config), config, told, onWebTransport, early = early, onRequest = onRequest)
}

/** The server role over [link]. */
@IgnorableReturnValue
internal suspend fun serveHttp3(
    link: QuicLink,
    connectionOptions: TransportConfig,
    options: Http3Told,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    goodbyes: Goodbyes = Goodbyes(),
    opener: UdpTargetOpener = UdpTargetOpener.Udp,
    relayOpener: UdpRelayOpener = UdpRelayOpener.Udp,
    early: EarlyRequests = NoneEarly,
    onRequest: suspend Http3ServerExchange.() -> Responded,
): QuicConnectionEnd =
    try {
        coroutineScope {
            val connection =
                Http3ServerConnection(
                    this,
                    link,
                    connectionOptions,
                    options.http3.qpackCapacity,
                    onRequest,
                    early,
                    options.http3.webTransport.routing(link, connectionOptions),
                    onWebTransport,
                    options,
                    opener,
                    relayOpener,
                )
            val joined =
                goodbyes.joined { said ->
                    launch { connection.stopAccepting() }.invokeOnCompletion { said.complete().let { } }.let { }
                }
            val idle = launch { connection.endWhenIdle() }
            try {
                connection.serve()
            } finally {
                idle.cancel()
                joined.dispose()
                connection.roleEnded()
            }
        }
    } finally {
        // After the scope: every stream handler of the connection has returned its buffers by now.
        link.releasePool()
    }
