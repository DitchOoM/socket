package com.ditchoom.http.h3.server

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.h3.Http3ReplaySafety
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.client.H3
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.webtransport.WebTransportOffer
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.routing
import com.ditchoom.http.h3.webtransport.transport
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.bind
import com.ditchoom.quic.trust.PeerCertificate
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A bound HTTP/3 server, handed to the [withHttp3Server] block. */
class Http3Server internal constructor(
    private val listener: QuicListener,
) {
    /** The port the server is bound to (resolves an ephemeral port when `port = 0` was requested). */
    val port: Int get() = listener.port
}

/**
 * Serves HTTP/3 (RFC 9114) on [port], handling each request with [onRequest], while [block] runs with the
 * bound [Http3Server] (to read [Http3Server.port] and drive clients, or `awaitCancellation()` to serve until
 * cancelled). Answers [block]'s value, or why nothing was served, as [QuicListener.Companion.bind] does.
 *
 * Every connection bootstraps the server control + (optionally) QPACK streams and hands its request streams to
 * [onRequest] as [Http3ServerExchange]s. The listener, and every connection on it, closes when [block] ends.
 *
 * [qpackCapacity] > 0 enables dynamic QPACK (RFC 9204) in both directions; 0 (default) is static-only.
 * With [QuicOptions.earlyData], a request that arrived as 0-RTT runs at once when [replaySafety]
 * says replaying it is harmless, and after the handshake is confirmed otherwise.
 * The server offers the `h3` ALPN; the default host `::` binds both families.
 *
 * With [WebTransportUse.On] the server advertises WebTransport, turns QUIC datagrams on, and hands every WebTransport
 * CONNECT to [onWebTransport] as a [WebTransportOffer]; with [WebTransportUse.Off] such a CONNECT is answered 501.
 */
suspend fun <R> withHttp3Server(
    engine: QuicEngine,
    port: Int = 0,
    tlsConfig: QuicTlsConfig,
    host: String = ANY_ADDRESS,
    quicOptions: QuicOptions = QuicOptions.Default,
    connectionOptions: TransportConfig = TransportConfig.Default,
    qpackCapacity: ByteCount = ByteCount.ZERO,
    replaySafety: Http3ReplaySafety = Http3ReplaySafety.SafeMethods,
    webTransport: WebTransportUse = WebTransportUse.Off,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Unit,
    block: suspend Http3Server.() -> R,
): Outcome<R> =
    QuicListener.bind(engine, port, H3, tlsConfig, quicOptions.forHttp3Server(webTransport.transport()), host) {
        runHttp3Server(connectionOptions, qpackCapacity, replaySafety, Http3WebTransport(webTransport, onWebTransport), onRequest, block)
    }

/**
 * [withHttp3Server] presenting a generated [certificate], whose private key touches disk only while the
 * server binds: the peer role a browser reaches by pinning [PeerCertificate.hash] through
 * `serverCertificateHashes`, with no DNS name or CA.
 */
suspend fun <R> withHttp3Server(
    engine: QuicEngine,
    port: Int = 0,
    certificate: PeerCertificate,
    host: String = ANY_ADDRESS,
    quicOptions: QuicOptions = QuicOptions.Default,
    connectionOptions: TransportConfig = TransportConfig.Default,
    qpackCapacity: ByteCount = ByteCount.ZERO,
    replaySafety: Http3ReplaySafety = Http3ReplaySafety.SafeMethods,
    webTransport: WebTransportUse = WebTransportUse.Off,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Unit,
    block: suspend Http3Server.() -> R,
): Outcome<R> {
    val listener =
        certificate
            .withPemFiles { tls -> QuicListener.bind(engine, port, H3, tls, quicOptions.forHttp3Server(webTransport.transport()), host) }
            .orReturn { return Outcome.failed(it) }
    val wt = Http3WebTransport(webTransport, onWebTransport)
    return try {
        Outcome.ok(listener.runHttp3Server(connectionOptions, qpackCapacity, replaySafety, wt, onRequest, block))
    } finally {
        withContext(NonCancellable) { listener.close() }
    }
}

/** Serves every connection of this listener while [block] runs; when [block] ends the serving stops. */
private suspend fun <R> QuicListener.runHttp3Server(
    connectionOptions: TransportConfig,
    qpackCapacity: ByteCount,
    replaySafety: Http3ReplaySafety,
    webTransport: Http3WebTransport,
    onRequest: suspend Http3ServerExchange.() -> Unit,
    block: suspend Http3Server.() -> R,
): R {
    val listener = this
    return coroutineScope {
        val serving =
            launch {
                listener.serve {
                    serveHttp3(QuicLink(this, connectionOptions), connectionOptions, qpackCapacity, replaySafety, webTransport, onRequest)
                }
            }
        try {
            Http3Server(listener).block()
        } finally {
            serving.cancel()
        }
    }
}

/**
 * Serves the HTTP/3 (RFC 9114) server role over ONE QUIC connection — the per-connection counterpart of
 * [withHttp3Server], for servers that own the listener themselves, to route each connection by its negotiated
 * ALPN, say, and share one UDP port between HTTP/3 and other QUIC protocols:
 *
 * ```kotlin
 * QuicListener.bind(engine, 443, Alpn(ApplicationProtocol.Http3, listOf(ApplicationProtocol("my-proto"))), tls) {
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
        onRequest,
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
    onRequest: suspend Http3ServerExchange.() -> Unit,
): QuicConnectionEnd =
    try {
        coroutineScope {
            Http3ServerConnection(
                this,
                link,
                connectionOptions,
                qpackCapacity,
                onRequest,
                replaySafety,
                webTransport.use.routing(link, connectionOptions),
                webTransport.onWebTransport,
            ).serve()
        }
    } finally {
        // After the scope: every stream handler of the connection has returned its buffers by now.
        link.releasePool()
    }

private const val ANY_ADDRESS = "::"
