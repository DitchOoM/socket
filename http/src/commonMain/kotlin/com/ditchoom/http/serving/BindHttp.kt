@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)
@file:MustUseReturnValues

package com.ditchoom.http.serving

import com.ditchoom.address.BindTo
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.client.Http1Alpn
import com.ditchoom.http.client.Http2Alpn
import com.ditchoom.http.h1.server.Http1ServedCore
import com.ditchoom.http.h1.server.Http1ServedOptions
import com.ditchoom.http.h2.server.ServedCore
import com.ditchoom.http.server.HttpListener
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.stoppingAfter
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.Tls

/**
 * Binds a server for HTTP/1.1 and HTTP/2; it does NOT include HTTP/3, which runs on QUIC and has `bindHttp3` of the module `http3`.
 *
 * It listens at [at] ([BindTo.Ephemeral] takes any free port, read [HttpListener.port]) and answers the server, or why nothing is bound:
 * [com.ditchoom.transport.NotBound], or [com.ditchoom.transport.ScopeEnded] when this owner began to end. Both versions run on the one port, and
 * the client picks:
 *
 * - With a [TlsServerConfig] the server offers `h2` and then `http/1.1` through ALPN, whatever that config lists. A client that says nothing of
 *   ALPN is served HTTP/1.1; one that offers only other protocols is refused in the handshake (RFC 7301 section 3.2).
 * - With [ServerTls.Plaintext] a client that begins with the HTTP/2 preface (prior knowledge, RFC 9113 section 3.3) is served HTTP/2, any other
 *   HTTP/1.1. There is no `h2c` upgrade.
 *
 * One handler serves both: it is written against [ServerExchange], and `request.head.version` says which version a request came by. What only a
 * stream of HTTP/2 has is on [com.ditchoom.http.h2.server.Http2ServerExchange], which the exchange is then.
 *
 * The server and its connections belong to this owner: its shutdown stops accepting and lets the requests in flight finish, each client told
 * in its version's words, a GOAWAY or `Connection: close`. [onThrow] is what a throw out of the owner's own block does to a connection. A throw out
 * of a request's handler ends that request alone: HTTP/2 resets its stream; HTTP/1.1 answers 500, or closes the one connection when the response had begun.
 *
 * ```kotlin given="identity: TlsIdentity"
 * connectionScope {
 *     val server = bindHttp(BindTo.anyAddress(Port(443)), TlsServerConfig.of(identity)).orReturn { return@connectionScope println(it) }
 *     server.serve { respond(Status.NoContent) }
 * }
 * ```
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.bindHttp(
    at: BindTo,
    tls: ServerTls,
    options: HttpServerOptions = HttpServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<HttpListener<ServerExchange>, NotBound> = bindServer(httpKind(config, options.onTcp()), at, tls, config, onThrow)

/** [bindHttp] with what HTTP/1.1 or HTTP/2 has alone, or a dispatcher. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.bindHttp(
    at: BindTo,
    tls: ServerTls,
    options: HttpTcpServerOptions,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<HttpListener<ServerExchange>, NotBound> = bindServer(httpKind(config, options), at, tls, config, onThrow)

/**
 * [bindHttp] (HTTP/1.1 and HTTP/2, not HTTP/3) on this owner, then [block] with the server as its receiver; the server stops accepting when [block]
 * ends, and its connections end with the owner. Answers [block]'s value, or why nothing was bound.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> ConnectionScope.bindHttp(
    at: BindTo,
    tls: ServerTls,
    options: HttpServerOptions = HttpServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend HttpListener<ServerExchange>.() -> R,
): Outcome<R, NotBound> {
    val server = bindHttp(at, tls, options.onTcp(), config, onThrow).orReturn { return Outcome.failed(it) }
    return Outcome.ok(stoppingAfter({ server.stopAccepting() }) { server.block() })
}

/** [bindHttp] with what HTTP/1.1 or HTTP/2 has alone, or a dispatcher. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> ConnectionScope.bindHttp(
    at: BindTo,
    tls: ServerTls,
    options: HttpTcpServerOptions,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend HttpListener<ServerExchange>.() -> R,
): Outcome<R, NotBound> {
    val server = bindHttp(at, tls, options, config, onThrow).orReturn { return Outcome.failed(it) }
    return Outcome.ok(stoppingAfter({ server.stopAccepting() }) { server.block() })
}

/**
 * [bindHttp] (HTTP/1.1 and HTTP/2, not HTTP/3) with an owner of its own for [block]: the server and its connections end when [block] does.
 *
 * ```kotlin given="identity: TlsIdentity"
 * bindHttp(BindTo.anyAddress(Port(443)), TlsServerConfig.of(identity)) {
 *     serve { respond(Status.NoContent) }
 * }
 * ```
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> bindHttp(
    at: BindTo,
    tls: ServerTls,
    options: HttpServerOptions = HttpServerOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend HttpListener<ServerExchange>.() -> R,
): Outcome<R, NotBound> = connectionScope(config, onThrow) { bindHttp(at, tls, options.onTcp(), config, onThrow, block) }

/** [bindHttp] with what HTTP/1.1 or HTTP/2 has alone, or a dispatcher. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> bindHttp(
    at: BindTo,
    tls: ServerTls,
    options: HttpTcpServerOptions,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend HttpListener<ServerExchange>.() -> R,
): Outcome<R, NotBound> = connectionScope(config, onThrow) { bindHttp(at, tls, options, config, onThrow, block) }

/** A server that speaks HTTP/1.1 and HTTP/2, on connections of [config]. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal fun httpKind(
    config: TransportConfig,
    options: HttpTcpServerOptions,
): ServerKind<ServerExchange> {
    val http1 = Http1ServedOptions(options.http1, options.shared, options.dispatcher)
    val http2 = Http2ServerOptions(options.shared, options.http2, options.dispatcher)
    return ServerKind("http-server", listOf(Http2Alpn, Http1Alpn)) { connection, handler, onThrow, runner ->
        val asHttp1 = { Http1ServedCore(connection.transport(config), http1, config.writePolicy, handler, onThrow, runner) }
        val asHttp2 = { ServedCore(connection.transport(config), http2, config.writePolicy, handler, onThrow, runner) }
        when (val tls = connection.tls) {
            Tls.None ->
                CleartextLink(
                    connection,
                    config.clocks.monotonic,
                    silence = options.shared.waits.idle,
                    slowness = options.shared.waits.head,
                    CleartextVersions(asHttp1, asHttp2),
                    onThrow,
                )
            is Tls.Negotiated ->
                when (val agreed = tls.alpn) {
                    is ProtocolNegotiation.Agreed -> if (agreed.protocol == Http2Alpn) asHttp2() else asHttp1()
                    ProtocolNegotiation.NotNegotiated,
                    ProtocolNegotiation.NotOffered,
                    ProtocolNegotiation.UnsupportedByPlatform,
                    -> asHttp1()
                }
        }
    }
}
