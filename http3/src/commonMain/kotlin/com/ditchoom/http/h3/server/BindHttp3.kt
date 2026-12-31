@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.http.h3.server

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Responded
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.Http3Layer
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.client.H3
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.underHttp3
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.routing
import com.ditchoom.http.server.HttpServer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.ownWork
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.EarlyData
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.trust.PeerCertificate
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.webtransport.WebTransportOffer
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A bound HTTP/3 server, from [bindHttp3]. It answers every request on every connection with the `onRequest` it was bound with,
 * and belongs to the owner it was bound on.
 */
@ExperimentalHttpApi
public class Http3Server internal constructor(
    private val listener: QuicListener<QuicConnection>,
    private val live: LiveHttp3Connections,
) : HttpServer {
    /** The port the server is bound to (the port drawn when an ephemeral one was requested). */
    override val port: Port get() = listener.port

    /**
     * Stops taking new connections and tells every connection it has that this server is going away (RFC 9114 §5.2): a GOAWAY
     * that names the largest possible id, one round trip later a GOAWAY that names the first id the server did not see, from
     * which a request is refused with `H3_REQUEST_REJECTED`. The requests below it run to their end, and the connections go on until
     * their owner ends them (its graceful end waits for those requests) or the client leaves. Returns once every connection
     * has been told. A second call waits for the same.
     */
    override suspend fun stopAccepting() {
        listener.stopAccepting()
        live.sayGoodbyeToAll()
    }
}

/**
 * Binds an HTTP/3 (RFC 9114) server at [at] over QUIC, run by [engine], offering the `h3` ALPN with the certificate of [tls],
 * and answers the server, or why nothing is served, as [bindQuic] does. Every request is handled by [onRequest] as an
 * [Http3ServerExchange]. The server and every connection on it belong to this owner: its graceful shutdown sends each connection
 * its GOAWAYs, lets the requests in flight finish, and closes it, then closes the socket. The default binds both families on a port the system gives.
 *
 * What the HTTP/3 layer does is [options]: [Http3ServerOptions.qpackCapacity] > 0 enables dynamic QPACK (RFC 9204) in both directions
 * (0, the default, is static-only); on a connection that accepts 0-RTT, a request that arrived in it runs at once when
 * [Http3ServerOptions.replaySafety] says replaying it is harmless, and after the handshake is confirmed otherwise. With
 * [WebTransportUse.On] in [Http3ServerOptions.webTransport] the server advertises WebTransport, turns QUIC datagrams on, and hands every
 * WebTransport CONNECT to [onWebTransport] as a [WebTransportOffer]; with [WebTransportUse.Off] such a CONNECT is answered 501. With
 * [com.ditchoom.http.h3.tunnel.UdpProxyUse.On] in [Http3ServerOptions.udpProxy] it carries UDP for the clients its admission lets in.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.bindHttp3(
    engine: QuicEngine,
    tls: QuicTlsConfig,
    at: BindTo = BindTo.Ephemeral,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    options: Http3ServerOptions = Http3ServerOptions.Default,
    config: TransportConfig = this.config,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Responded,
): Outcome<Http3Server, Failure> =
    boundForHttp3(engine, at, tls, quicOptions.forHttp3Server(options.transport()), config.underHttp3())
        .fold({ listener -> Outcome.ok(serving(listener, config, options, onWebTransport, onRequest)) }, { Outcome.failed(it) })

/** The listener under a server: one that accepts 0-RTT when [quic] says so, which HTTP/3 asks per request ([Http3ServerOptions.replaySafety]). */
@OptIn(InternalQuicApi::class)
private suspend fun ConnectionScope.boundForHttp3(
    engine: QuicEngine,
    at: BindTo,
    tls: QuicTlsConfig,
    quic: QuicServerOptions,
    config: TransportConfig,
): Outcome<QuicListener<QuicConnection>, NotBound> =
    when (quic.earlyData) {
        EarlyDataRule.Refused -> bindQuic(engine, at, H3, tls, quic, config)
        EarlyDataRule.Accepted -> bindQuic(engine, at, H3, tls, EarlyData.Accepted, quic, config)
    }

/** [bindHttp3] presenting a generated [certificate], whose private key stays in memory. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.bindHttp3(
    engine: QuicEngine,
    certificate: PeerCertificate,
    at: BindTo = BindTo.Ephemeral,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    options: Http3ServerOptions = Http3ServerOptions.Default,
    config: TransportConfig = this.config,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Responded,
): Outcome<Http3Server, Failure> =
    certificate.withIdentity { identity ->
        bindHttp3(engine, QuicTlsConfig.of(identity), at, quicOptions, options, config, onWebTransport, onRequest)
    }

/** [bindHttp3] on this owner, then [block] with the server as its receiver; the server stops accepting ([Http3Server.stopAccepting]) when [block] ends. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> ConnectionScope.bindHttp3(
    engine: QuicEngine,
    tls: QuicTlsConfig,
    at: BindTo = BindTo.Ephemeral,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    options: Http3ServerOptions = Http3ServerOptions.Default,
    config: TransportConfig = this.config,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Responded,
    block: @IoDsl suspend Http3Server.() -> R,
): Outcome<R, Failure> =
    bindHttp3(
        engine,
        tls,
        at,
        quicOptions,
        options,
        config,
        onWebTransport,
        onRequest,
    ).running(block)

/** [block] on the server this answers, which stops accepting when it ends; the bind's failure is the answer when there is no server. */
private suspend fun <R> Outcome<Http3Server, Failure>.running(block: suspend Http3Server.() -> R): Outcome<R, Failure> =
    fold(
        { server ->
            try {
                Outcome.ok(server.block())
            } finally {
                withContext(NonCancellable) { server.stopAccepting() }
            }
        },
        { Outcome.failed(it) },
    )

/** [bindHttp3]'s block form presenting a generated [certificate]. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> ConnectionScope.bindHttp3(
    engine: QuicEngine,
    certificate: PeerCertificate,
    at: BindTo = BindTo.Ephemeral,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    options: Http3ServerOptions = Http3ServerOptions.Default,
    config: TransportConfig = this.config,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Responded,
    block: @IoDsl suspend Http3Server.() -> R,
): Outcome<R, Failure> =
    // The private key goes to the TLS stack in memory: it is never in a file.
    bindHttp3(engine, certificate, at, quicOptions, options, config, onWebTransport, onRequest)
        .running(block)

/** [bindHttp3] with an owner of its own for [block]: the server, its connections and its socket end when [block] does. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> bindHttp3(
    engine: QuicEngine,
    tls: QuicTlsConfig,
    at: BindTo = BindTo.Ephemeral,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    options: Http3ServerOptions = Http3ServerOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Responded,
    block: @IoDsl suspend Http3Server.() -> R,
): Outcome<R, Failure> =
    connectionScope(config) {
        bindHttp3(engine, tls, at, quicOptions, options, config, onWebTransport, onRequest, block)
    }

/** [bindHttp3] with an owner of its own, presenting a generated [certificate]. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> bindHttp3(
    engine: QuicEngine,
    certificate: PeerCertificate,
    at: BindTo = BindTo.Ephemeral,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    options: Http3ServerOptions = Http3ServerOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Responded,
    block: @IoDsl suspend Http3Server.() -> R,
): Outcome<R, Failure> =
    connectionScope(config) {
        bindHttp3(
            engine,
            certificate,
            at,
            quicOptions,
            options,
            config,
            onWebTransport,
            onRequest,
            block,
        )
    }

/**
 * Serves every connection of [listener], which the owner holds, in a scope of its own that ends with the listener: the serve
 * returns once the listener closed and every handler returned.
 */
private fun serving(
    listener: QuicListener<QuicConnection>,
    config: TransportConfig,
    options: Http3ServerOptions,
    onWebTransport: suspend (WebTransportOffer) -> Unit,
    onRequest: suspend Http3ServerExchange.() -> Responded,
): Http3Server {
    val live = LiveHttp3Connections()
    CoroutineScope(SupervisorJob() + ownWork + CoroutineName("h3-server")).launch {
        listener.serve {
            val served = options.served(config)
            serveHttp3(QuicLink(this, served), served, options, onWebTransport, live, onRequest = onRequest)
        }
    }
    return Http3Server(listener, live)
}

/**
 * The HTTP/3 layers of a server's live connections, so its [Http3Server.stopAccepting] can tell each of them it is going away,
 * and one that joins after that is told as it joins.
 */
internal class LiveHttp3Connections {
    private val lock = Mutex()
    private val layers = LinkedHashSet<Http3Layer>()
    private var stopped = false

    /** [layer] is live while [block] runs. Answers whether the server had already stopped accepting: [layer] is to say goodbye at once. */
    suspend fun <T> joined(
        layer: Http3Layer,
        onStopped: suspend CoroutineScope.() -> Unit,
        block: suspend () -> T,
    ): T {
        val late =
            lock.withLock {
                layers.add(layer)
                stopped
            }
        return coroutineScope {
            if (late) launch { onStopped() }
            try {
                block()
            } finally {
                withContext(NonCancellable) { lock.withLock { layers.remove(layer) } }
            }
        }
    }

    /** Every live connection says goodbye, at the same time; a connection that joins later does as it joins. */
    suspend fun sayGoodbyeToAll() {
        val told =
            lock.withLock {
                stopped = true
                layers.toList()
            }
        coroutineScope { for (layer in told) launch { layer.sayGoodbye() } }
    }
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
 * with [Http3ServerOptions.webTransport] or [Http3ServerOptions.udpProxy] on, also turn the listener's datagrams on, or every session and
 * tunnel is refused for want of them.
 * [onWebTransport] answers each WebTransport CONNECT when [Http3ServerOptions.webTransport] is on.
 *
 * @throws com.ditchoom.quic.QuicStreamsAlreadyHandledException when another call handles the
 *   connection's streams.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun QuicConnection.serveHttp3(
    connectionOptions: TransportConfig = TransportConfig.Default,
    options: Http3ServerOptions = Http3ServerOptions.Default,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Responded,
): QuicConnectionEnd =
    serveHttp3(
        QuicLink(this, options.served(connectionOptions)),
        options.served(connectionOptions),
        options,
        onWebTransport,
        live = null,
        onRequest = onRequest,
    )

/** The server role over [link]. */
@IgnorableReturnValue
internal suspend fun serveHttp3(
    link: QuicLink,
    connectionOptions: TransportConfig,
    options: Http3ServerOptions,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    live: LiveHttp3Connections? = null,
    opener: UdpTargetOpener = UdpTargetOpener.Udp,
    relayOpener: UdpRelayOpener = UdpRelayOpener.Udp,
    onRequest: suspend Http3ServerExchange.() -> Responded,
): QuicConnectionEnd =
    try {
        coroutineScope {
            val connection =
                Http3ServerConnection(
                    this,
                    link,
                    connectionOptions,
                    options.qpackCapacity,
                    onRequest,
                    options.replaySafety,
                    options.webTransport.routing(link, connectionOptions),
                    onWebTransport,
                    options,
                    opener,
                    relayOpener,
                )
            try {
                if (live == null) {
                    connection.serve()
                } else {
                    live.joined(connection.layer, onStopped = { connection.stopAccepting() }) { connection.serve() }
                }
            } finally {
                connection.roleEnded()
            }
        }
    } finally {
        // After the scope: every stream handler of the connection has returned its buffers by now.
        link.releasePool()
    }
