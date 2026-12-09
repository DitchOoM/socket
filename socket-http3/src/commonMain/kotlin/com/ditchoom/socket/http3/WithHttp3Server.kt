package com.ditchoom.socket.http3

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicServe
import com.ditchoom.socket.quic.QuicTlsConfig
import com.ditchoom.socket.quic.serveQuic
import com.ditchoom.socket.quic.trust.PeerCertificate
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
 * cancelled). Answers [block]'s value, or why nothing was served, as [serveQuic] does.
 *
 * Every connection bootstraps the server control + (optionally) QPACK streams and hands its request streams to
 * [onRequest] as [Http3ServerExchange]s. The listener, and every connection on it, closes when [block] ends.
 *
 * [qpackCapacity] > 0 enables dynamic QPACK (RFC 9204) in both directions; 0 (default) is static-only.
 * With [QuicOptions.enableEarlyData], a request that arrived as 0-RTT runs at once when [replaySafety]
 * says replaying it is harmless, and after the handshake is confirmed otherwise.
 * [quicOptions] defaults to the `h3` ALPN — keep [ApplicationProtocol.H3] in [QuicOptions.applicationProtocols] for HTTP/3. The
 * default host `::` binds both families.
 */
suspend fun <R> withHttp3Server(
    port: Int = 0,
    tlsConfig: QuicTlsConfig,
    host: String = ANY_ADDRESS,
    quicOptions: QuicOptions = QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3)),
    connectionOptions: TransportConfig = TransportConfig.Default,
    qpackCapacity: Long = 0,
    replaySafety: Http3ReplaySafety = Http3ReplaySafety.SafeMethods,
    onRequest: suspend Http3ServerExchange.() -> Unit,
    block: suspend Http3Server.() -> R,
): QuicServe<R> =
    serveQuic(tlsConfig, quicOptions.forHttp3Server(), port, host) { listener ->
        listener.runHttp3Server(connectionOptions, qpackCapacity, replaySafety, onRequest, block)
    }

/**
 * [withHttp3Server] presenting a generated [certificate], whose private key touches disk only while the
 * server binds: the peer role a browser reaches by pinning [PeerCertificate.hash] through
 * `serverCertificateHashes`, with no DNS name or CA.
 */
suspend fun <R> withHttp3Server(
    port: Int = 0,
    certificate: PeerCertificate,
    host: String = ANY_ADDRESS,
    quicOptions: QuicOptions = QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3)),
    connectionOptions: TransportConfig = TransportConfig.Default,
    qpackCapacity: Long = 0,
    replaySafety: Http3ReplaySafety = Http3ReplaySafety.SafeMethods,
    onRequest: suspend Http3ServerExchange.() -> Unit,
    block: suspend Http3Server.() -> R,
): QuicServe<R> =
    when (val served = certificate.withPemFiles { tls -> serveQuic(tls, quicOptions.forHttp3Server(), port, host) }) {
        is QuicServe.NotServing -> served
        is QuicServe.Serving ->
            try {
                QuicServe.Serving(served.value.runHttp3Server(connectionOptions, qpackCapacity, replaySafety, onRequest, block))
            } finally {
                withContext(NonCancellable) { served.value.close() }
            }
    }

/** Serves every connection of this listener while [block] runs; when [block] ends the serving stops. */
private suspend fun <R> QuicListener.runHttp3Server(
    connectionOptions: TransportConfig,
    qpackCapacity: Long,
    replaySafety: Http3ReplaySafety,
    onRequest: suspend Http3ServerExchange.() -> Unit,
    block: suspend Http3Server.() -> R,
): R {
    val listener = this
    return coroutineScope {
        val serving =
            launch {
                listener.handleConnections { connection ->
                    connection.serveHttp3(connectionOptions, qpackCapacity, replaySafety, onRequest)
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
 * serveQuic(tls, QuicOptions(listOf(ApplicationProtocol.H3, ApplicationProtocol("my-proto")))) { listener ->
 *     listener.handleConnections { connection ->
 *         when (connection.handshake.applicationProtocol) {
 *             ApplicationProtocol.H3 -> connection.serveHttp3(onRequest = { /* … */ })
 *             else -> { /* raw QUIC streams/datagrams */ }
 *         }
 *     }
 * }
 * ```
 *
 * Bootstraps the server control + (optionally) QPACK streams and hands each request stream to [onRequest].
 * HTTP/3 handles every stream the client opens, so the connection is HTTP/3's from here. Returns how the
 * connection ended, once it has and every request handler has returned. Because the caller builds the
 * [QuicOptions], keep [ApplicationProtocol.H3] in the ALPN offer and let the client open unidirectional streams.
 *
 * @throws com.ditchoom.socket.quic.QuicStreamsAlreadyHandledException when another call handles the
 *   connection's streams.
 */
suspend fun QuicConnection.serveHttp3(
    connectionOptions: TransportConfig = TransportConfig.Default,
    qpackCapacity: Long = 0,
    replaySafety: Http3ReplaySafety = Http3ReplaySafety.SafeMethods,
    onRequest: suspend Http3ServerExchange.() -> Unit,
): QuicConnectionEnd = serveHttp3(QuicLink(this, connectionOptions), connectionOptions, qpackCapacity, replaySafety, onRequest)

/** The server role over [link]. */
internal suspend fun serveHttp3(
    link: QuicLink,
    connectionOptions: TransportConfig,
    qpackCapacity: Long,
    replaySafety: Http3ReplaySafety,
    onRequest: suspend Http3ServerExchange.() -> Unit,
): QuicConnectionEnd =
    try {
        coroutineScope {
            Http3ServerConnection(this, link, connectionOptions, qpackCapacity, onRequest, replaySafety).serve()
        }
    } finally {
        // After the scope: every stream handler of the connection has returned its buffers by now.
        link.releasePool()
    }

private const val ANY_ADDRESS = "::"
