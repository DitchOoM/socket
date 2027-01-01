@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    EngineApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)
@file:MustUseReturnValues

package com.ditchoom.http.h2.server

import com.ditchoom.address.BindTo
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.client.Http2Alpn
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.http.h2.RequestKind
import com.ditchoom.http.server.HttpListener
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServedConnection
import com.ditchoom.http.serving.Http2ServerOptions
import com.ditchoom.http.serving.ServerKind
import com.ditchoom.http.serving.ServingExchange
import com.ditchoom.http.serving.bindServer
import com.ditchoom.http.serving.onTcp
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Transport
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.HandlerRunner
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.stoppingAfter
import kotlin.time.Duration

/**
 * Serves one already-accepted connection ([transport]: a link handed over after ALPN, an in-memory link of a test, a custom listener's)
 * as the HTTP/2 server role, and answers once it ended: how it ended and how many exchanges it left unanswered, or `ScopeEnded` when this
 * owner began to end first. The connection belongs to this owner: its graceful end says the two-step GOAWAY (RFC 9113 section 6.8)
 * and lets the streams in flight finish; its immediate end cuts them.
 *
 * [onRequest] runs once per well-formed request, on this owner's [TransportConfig.workers], and returns what its answer became: the only way to
 * make a [Responded] is to answer. A throw out of it resets THAT stream with INTERNAL_ERROR, never the connection. Main-thread safe:
 * nothing blocks, and the connection is pumped on the dispatcher of its options ([com.ditchoom.http.serving.withDispatcher]).
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.serveHttp2(
    transport: Transport,
    options: HttpServerOptions = HttpServerOptions.Default,
    onRequest: suspend Http2ServerExchange.() -> Responded,
): Outcome<ServedConnection, Failure> {
    refusal()?.let { return Outcome.failed(it) }
    return ServedCore(transport, options.onTcp(), config.writePolicy, onRequest, onThrow, HandlerRunner(config.workers)).serveOn(this)
}

/** [serveHttp2] with what HTTP/2 has alone, or a dispatcher. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.serveHttp2(
    transport: Transport,
    options: Http2ServerOptions,
    onRequest: suspend Http2ServerExchange.() -> Responded,
): Outcome<ServedConnection, Failure> {
    refusal()?.let { return Outcome.failed(it) }
    return ServedCore(transport, options, config.writePolicy, onRequest, onThrow, HandlerRunner(config.workers)).serveOn(this)
}

/**
 * Binds an HTTP/2 server at [at] ([BindTo.Ephemeral] takes any free port, read [HttpListener.port]) and answers it, or why nothing is bound:
 * [com.ditchoom.transport.NotBound], or [com.ditchoom.transport.ScopeEnded] when this owner began to end. It speaks HTTP/2 alone, chosen by
 * [tls]: a [TlsServerConfig] offers `h2` through ALPN whatever that config lists, and [ServerTls.Plaintext] is for clients that know the server
 * speaks HTTP/2 (prior knowledge, RFC 9113 section 3.3; there is no `h2c` upgrade). The server and its connections belong to this owner: its
 * shutdown stops accepting, says the two-step GOAWAY (RFC 9113 section 6.8) and lets the requests in flight finish. [onThrow] is what a throw
 * out of the owner's own block does to a connection; a throw out of a request's handler resets that request alone.
 *
 * ```kotlin given="identity: TlsIdentity"
 * connectionScope {
 *     val server = bindHttp2(BindTo.anyAddress(Port(443)), TlsServerConfig.of(identity)).orReturn { return@connectionScope println(it) }
 *     server.serve { respond(Status.NoContent) }
 * }
 * ```
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.bindHttp2(
    at: BindTo,
    tls: ServerTls,
    options: HttpServerOptions = HttpServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<HttpListener<Http2ServerExchange>, NotBound> = bindServer(http2Kind(config, options.onTcp()), at, tls, config, onThrow)

/** [bindHttp2] with what HTTP/2 has alone, or a dispatcher. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.bindHttp2(
    at: BindTo,
    tls: ServerTls,
    options: Http2ServerOptions,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<HttpListener<Http2ServerExchange>, NotBound> = bindServer(http2Kind(config, options), at, tls, config, onThrow)

/** A server that speaks HTTP/2 alone. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal fun http2Kind(
    config: TransportConfig,
    options: Http2ServerOptions,
): ServerKind<Http2ServerExchange> =
    ServerKind("h2-server", listOf(Http2Alpn)) { connection, handler, onThrow, runner ->
        ServedCore(connection.transport(config), options, config.writePolicy, handler, onThrow, runner)
    }

/**
 * [bindHttp2] on this owner, then [block] with the server as its receiver; the server stops accepting when [block] ends, and its connections
 * end with the owner. Answers [block]'s value, or why nothing was bound.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> ConnectionScope.bindHttp2(
    at: BindTo,
    tls: ServerTls,
    options: HttpServerOptions = HttpServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend HttpListener<Http2ServerExchange>.() -> R,
): Outcome<R, NotBound> {
    val server = bindHttp2(at, tls, options.onTcp(), config, onThrow).orReturn { return Outcome.failed(it) }
    return Outcome.ok(stoppingAfter({ server.stopAccepting() }) { server.block() })
}

/** [bindHttp2] with what HTTP/2 has alone, or a dispatcher. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> ConnectionScope.bindHttp2(
    at: BindTo,
    tls: ServerTls,
    options: Http2ServerOptions,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend HttpListener<Http2ServerExchange>.() -> R,
): Outcome<R, NotBound> {
    val server = bindHttp2(at, tls, options, config, onThrow).orReturn { return Outcome.failed(it) }
    return Outcome.ok(stoppingAfter({ server.stopAccepting() }) { server.block() })
}

/**
 * [bindHttp2] with an owner of its own for [block]: the server and its connections end when [block] does.
 *
 * ```kotlin given="identity: TlsIdentity"
 * bindHttp2(BindTo.anyAddress(Port(443)), TlsServerConfig.of(identity)) {
 *     serve { respond(Status.NoContent) }
 * }
 * ```
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> bindHttp2(
    at: BindTo,
    tls: ServerTls,
    options: HttpServerOptions = HttpServerOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend HttpListener<Http2ServerExchange>.() -> R,
): Outcome<R, NotBound> = connectionScope(config, onThrow) { bindHttp2(at, tls, options.onTcp(), config, onThrow, block) }

/** [bindHttp2] with what HTTP/2 has alone, or a dispatcher. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun <R> bindHttp2(
    at: BindTo,
    tls: ServerTls,
    options: Http2ServerOptions,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend HttpListener<Http2ServerExchange>.() -> R,
): Outcome<R, NotBound> = connectionScope(config, onThrow) { bindHttp2(at, tls, options, config, onThrow, block) }

/** The exchange a handler is called with: every version's ([ServingExchange]), and what only a stream has. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class ServerExchangeHandle(
    val lane: ServerLane,
) : ServingExchange(lane),
    Http2ServerExchange {
    override val stream: H2Stream get() = lane.id
    override val kind: RequestKind get() = lane.kind

    @InternalHttpApi
    override suspend fun answerStreaming(head: ResponseHead): StreamedAnswer {
        if (!lane.answer(head, lane)) return StreamedAnswer.Already(Responded.AlreadyAnswered(lane.responded.await()))
        // What is read from now on is no request's content: the two ends may be silent for as long as they like.
        lane.pipe.readGap = Duration.INFINITE
        return StreamedAnswer.Begun(ServedStream(lane))
    }

    override fun reset(code: H2StreamCode): Responded {
        lane.askCut(code.code)
        return Responded.Reset(code.code)
    }

    override fun toString(): String = "Http2ServerExchange(${lane.id})"
}
