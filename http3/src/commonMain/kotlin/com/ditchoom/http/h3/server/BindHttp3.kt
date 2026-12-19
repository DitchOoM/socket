@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.server

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.h3.Http3Layer
import com.ditchoom.http.h3.Http3ReplaySafety
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.client.H3
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.webtransport.WebTransportOffer
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.routing
import com.ditchoom.http.h3.webtransport.transport
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.trust.PeerCertificate
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port

/**
 * A bound HTTP/3 server, from [bindHttp3]. It answers every request on every connection with the `onRequest` it was bound with,
 * and belongs to the owner it was bound on.
 */
class Http3Server internal constructor(
    private val listener: QuicListener,
    private val live: LiveHttp3Connections,
) {
    /** The port the server is bound to (resolves an ephemeral port when `port = 0` was requested). */
    val port: Int get() = listener.port

    /**
     * Stops taking new connections and tells every connection it has that this server is going away (RFC 9114 §5.2): a GOAWAY
     * that names the largest possible id, one round trip later a GOAWAY that names the first id the server did not see, from
     * which a request is refused with `H3_REQUEST_REJECTED`. The requests below it run to their end, and the connections go on until
     * their owner ends them (its graceful end waits for those requests) or the client leaves. Returns once every connection
     * has been told. A second call waits for the same.
     */
    suspend fun stopAccepting() {
        listener.stopAccepting()
        live.sayGoodbyeToAll()
    }
}

/**
 * Binds an HTTP/3 (RFC 9114) server on [port] over QUIC, run by [engine], offering the `h3` ALPN with the certificate of [tls],
 * and answers the server, or why nothing is served, as [bindQuic] does. Every request is handled by [onRequest] as an
 * [Http3ServerExchange]. The server and every connection on it belong to this owner: its graceful shutdown sends each connection
 * its GOAWAYs, lets the requests in flight finish, and closes it, then closes the socket. The default host `::` binds both families.
 *
 * [qpackCapacity] > 0 enables dynamic QPACK (RFC 9204) in both directions; 0 (default) is static-only. With
 * [QuicOptions.earlyData], a request that arrived as 0-RTT runs at once when [replaySafety] says replaying it is harmless, and
 * after the handshake is confirmed otherwise.
 *
 * With [WebTransportUse.On] the server advertises WebTransport, turns QUIC datagrams on, and hands every WebTransport CONNECT to
 * [onWebTransport] as a [WebTransportOffer]; with [WebTransportUse.Off] such a CONNECT is answered 501.
 */
suspend fun ConnectionScope.bindHttp3(
    engine: QuicEngine,
    tls: QuicTlsConfig,
    port: Int = 0,
    host: String = ANY_ADDRESS,
    quicOptions: QuicOptions = QuicOptions.Default,
    config: TransportConfig = this.config,
    qpackCapacity: ByteCount = ByteCount.ZERO,
    replaySafety: Http3ReplaySafety = Http3ReplaySafety.SafeMethods,
    webTransport: WebTransportUse = WebTransportUse.Off,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Unit,
): Outcome<Http3Server> =
    bindQuic(engine, BindTo.at(IpAddress(host), port), H3, tls, quicOptions.forHttp3Server(webTransport.transport()), config = config)
        .fold({ listener ->
            Outcome.ok(
                serving(listener, config, qpackCapacity, replaySafety, Http3WebTransport(webTransport, onWebTransport), onRequest),
            )
        }, {
            Outcome.failed(it)
        })

/** [bindHttp3] presenting a generated [certificate], whose private key touches disk only while the server binds. */
suspend fun ConnectionScope.bindHttp3(
    engine: QuicEngine,
    certificate: PeerCertificate,
    port: Int = 0,
    host: String = ANY_ADDRESS,
    quicOptions: QuicOptions = QuicOptions.Default,
    config: TransportConfig = this.config,
    qpackCapacity: ByteCount = ByteCount.ZERO,
    replaySafety: Http3ReplaySafety = Http3ReplaySafety.SafeMethods,
    webTransport: WebTransportUse = WebTransportUse.Off,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Unit,
): Outcome<Http3Server> =
    certificate.withPemFiles { tls ->
        bindHttp3(engine, tls, at = BindTo.at(IpAddress(host), port), quicOptions, config, qpackCapacity, replaySafety, webTransport, onWebTransport, onRequest)
    }

/** [bindHttp3] on this owner, then [block] with the server as its receiver; the server stops accepting ([Http3Server.stopAccepting]) when [block] ends. */
suspend fun <R> ConnectionScope.bindHttp3(
    engine: QuicEngine,
    tls: QuicTlsConfig,
    port: Int = 0,
    host: String = ANY_ADDRESS,
    quicOptions: QuicOptions = QuicOptions.Default,
    config: TransportConfig = this.config,
    qpackCapacity: ByteCount = ByteCount.ZERO,
    replaySafety: Http3ReplaySafety = Http3ReplaySafety.SafeMethods,
    webTransport: WebTransportUse = WebTransportUse.Off,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Unit,
    block: @IoDsl suspend Http3Server.() -> R,
): Outcome<R> =
    bindHttp3(
        engine,
        tls,
        at = BindTo.at(IpAddress(host), port),
        quicOptions,
        config,
        qpackCapacity,
        replaySafety,
        webTransport,
        onWebTransport,
        onRequest,
    ).running(block)

/** [block] on the server this answers, which stops accepting when it ends; the bind's failure is the answer when there is no server. */
private suspend fun <R> Outcome<Http3Server>.running(block: suspend Http3Server.() -> R): Outcome<R> =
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
suspend fun <R> ConnectionScope.bindHttp3(
    engine: QuicEngine,
    certificate: PeerCertificate,
    port: Int = 0,
    host: String = ANY_ADDRESS,
    quicOptions: QuicOptions = QuicOptions.Default,
    config: TransportConfig = this.config,
    qpackCapacity: ByteCount = ByteCount.ZERO,
    replaySafety: Http3ReplaySafety = Http3ReplaySafety.SafeMethods,
    webTransport: WebTransportUse = WebTransportUse.Off,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Unit,
    block: @IoDsl suspend Http3Server.() -> R,
): Outcome<R> =
    // Bound inside the key's files, run outside them: the private key touches disk only while the server binds.
    bindHttp3(engine, certificate, at = BindTo.at(IpAddress(host), port), quicOptions, config, qpackCapacity, replaySafety, webTransport, onWebTransport, onRequest)
        .running(block)

/** [bindHttp3] with an owner of its own for [block]: the server, its connections and its socket end when [block] does. */
suspend fun <R> bindHttp3(
    engine: QuicEngine,
    tls: QuicTlsConfig,
    port: Int = 0,
    host: String = ANY_ADDRESS,
    quicOptions: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    qpackCapacity: ByteCount = ByteCount.ZERO,
    replaySafety: Http3ReplaySafety = Http3ReplaySafety.SafeMethods,
    webTransport: WebTransportUse = WebTransportUse.Off,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Unit,
    block: @IoDsl suspend Http3Server.() -> R,
): Outcome<R> =
    connectionScope(config) {
        bindHttp3(engine, tls, at = BindTo.at(IpAddress(host), port), quicOptions, config, qpackCapacity, replaySafety, webTransport, onWebTransport, onRequest, block)
    }

/** [bindHttp3] with an owner of its own, presenting a generated [certificate]. */
suspend fun <R> bindHttp3(
    engine: QuicEngine,
    certificate: PeerCertificate,
    port: Int = 0,
    host: String = ANY_ADDRESS,
    quicOptions: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    qpackCapacity: ByteCount = ByteCount.ZERO,
    replaySafety: Http3ReplaySafety = Http3ReplaySafety.SafeMethods,
    webTransport: WebTransportUse = WebTransportUse.Off,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Unit,
    block: @IoDsl suspend Http3Server.() -> R,
): Outcome<R> =
    connectionScope(config) {
        bindHttp3(
            engine,
            certificate,
            at = BindTo.at(IpAddress(host), port),
            quicOptions,
            config,
            qpackCapacity,
            replaySafety,
            webTransport,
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
    listener: QuicListener,
    config: TransportConfig,
    qpackCapacity: ByteCount,
    replaySafety: Http3ReplaySafety,
    webTransport: Http3WebTransport,
    onRequest: suspend Http3ServerExchange.() -> Unit,
): Http3Server {
    val live = LiveHttp3Connections()
    CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("h3-server")).launch {
        listener.serve {
            serveHttp3(QuicLink(this, config), config, qpackCapacity, replaySafety, webTransport, live, onRequest)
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
 * bindQuic(engine, BindTo.anyAddress(Port(443)), Alpn(ApplicationProtocol.Http3, listOf(ApplicationProtocol("my-proto"))), tls) {
 *     serve {
 *         when (handshake.applicationProtocol) {
 *             ApplicationProtocol.Http3 -> serveHttp3(onRequest = { /* … */ })
 *             else -> { /* raw QUIC streams/datagrams */ }
 *         }
 *     }
 * }
 * ```
 *
 * Bootstraps the server control + (optionally) QPACK streams and hands each request stream to [onRequest].
 * HTTP/3 handles every stream the client opens, so the connection is HTTP/3's from here. Returns how the
 * connection ended, once it has and every request handler has returned. Because the caller binds the
 * listener, keep [ApplicationProtocol.Http3] in its [com.ditchoom.quic.Alpn] and let the client open unidirectional streams;
 * with [WebTransportUse.On], also turn the listener's datagrams on, or every session is refused for want of them.
 * [onWebTransport] answers each WebTransport CONNECT when [webTransport] is on.
 *
 * @throws com.ditchoom.quic.QuicStreamsAlreadyHandledException when another call handles the
 *   connection's streams.
 */
suspend fun QuicConnection.serveHttp3(
    connectionOptions: TransportConfig = TransportConfig.Default,
    qpackCapacity: ByteCount = ByteCount.ZERO,
    replaySafety: Http3ReplaySafety = Http3ReplaySafety.SafeMethods,
    webTransport: WebTransportUse = WebTransportUse.Off,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Unit,
): QuicConnectionEnd =
    serveHttp3(
        QuicLink(this, connectionOptions),
        connectionOptions,
        qpackCapacity,
        replaySafety,
        Http3WebTransport(webTransport, onWebTransport),
        live = null,
        onRequest = onRequest,
    )

/** A server's WebTransport use and the handler that answers its CONNECTs. */
internal class Http3WebTransport(
    val use: WebTransportUse,
    val onWebTransport: suspend (WebTransportOffer) -> Unit,
) {
    companion object {
        val Off = Http3WebTransport(WebTransportUse.Off) {}
    }
}

/** The server role over [link]. */
internal suspend fun serveHttp3(
    link: QuicLink,
    connectionOptions: TransportConfig,
    qpackCapacity: ByteCount,
    replaySafety: Http3ReplaySafety,
    webTransport: Http3WebTransport = Http3WebTransport.Off,
    live: LiveHttp3Connections? = null,
    onRequest: suspend Http3ServerExchange.() -> Unit,
): QuicConnectionEnd =
    try {
        coroutineScope {
            val connection =
                Http3ServerConnection(
                    this,
                    link,
                    connectionOptions,
                    qpackCapacity,
                    onRequest,
                    replaySafety,
                    webTransport.use.routing(link, connectionOptions),
                    webTransport.onWebTransport,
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

private const val ANY_ADDRESS = "::"
