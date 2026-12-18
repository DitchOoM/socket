@file:Suppress("unused", "UNUSED_PARAMETER")
@file:OptIn(
    ExperimentalContracts::class,
    InternalIoApi::class,
    ExperimentalHttpApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.quic.InternalQuicApi::class,
)

package com.ditchoom.scopesketch

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.client.Authority
import com.ditchoom.http.client.Http
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.server.Http3ServerExchange
import com.ditchoom.http.h3.webtransport.WebTransportOffer
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.ANY_ADDRESS
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicPeer
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.StreamOpen
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Where
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.WebTransportOptions
import com.ditchoom.webtransport.WebTransportSession
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

// ---------------------------------------------------------------------------------------------------------------- TCP + TLS

/** Plain form: the connection is [this] owner's until it ends or is closed. TLS comes from [config] (`withTls`). */
suspend fun ConnectionScope.connectTcp(
    host: String,
    port: Int,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<TcpConnection> = TODO()

/** Block form on an owner: the connection ends with [block], or earlier if the owner ends. */
suspend fun <R> ConnectionScope.connectTcp(
    host: String,
    port: Int,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend TcpConnection.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    TODO()
}

/** Block form with no owner around: makes its own, which ends with [block]. There is no plain form without an owner. */
suspend fun <R> connectTcp(
    host: String,
    port: Int,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend TcpConnection.() -> R,
): Outcome<R> {
    contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
    TODO()
}

/** One accepted connection, before its handler: what [TcpListener.serve]'s `group` chooses by. */
class Accept(
    /** 0 for the first connection this server accepted, then 1, 2, … */
    val number: Long,
    val at: Where.Link,
)

/** A bound TCP server: today's `BoundServer`, renamed as QUIC's, with `close()` split into [stopAccepting] and the owner's shutdown. */
interface TcpListener {
    val port: Int

    /**
     * Runs [handler] for every accepted connection, each owned by the [group] chosen for it (the binding owner by default).
     * [onDrain] runs on a connection when its owner drains it, before its graceful close: your "please move".
     */
    suspend fun serve(
        group: (Accept) -> ConnectionScope = { TODO() },
        onThrow: OnThrow = OnThrow.Cut,
        onDrain: suspend TcpConnection.() -> Unit = {},
        handler: @IoDsl suspend TcpConnection.() -> Unit,
    )

    /** Closes the listening socket. Accepted connections go on with their handlers and their owners. */
    suspend fun stopAccepting()
}

suspend fun ConnectionScope.bindTcp(
    port: Int,
    config: TransportConfig = this.config,
    host: String? = null,
    backlog: Int = 0,
): Outcome<TcpListener> = TODO()

suspend fun <R> ConnectionScope.bindTcp(
    port: Int,
    config: TransportConfig = this.config,
    host: String? = null,
    backlog: Int = 0,
    block: @IoDsl suspend TcpListener.() -> R,
): Outcome<R> = TODO()

suspend fun <R> bindTcp(
    port: Int,
    config: TransportConfig = TransportConfig.Default,
    host: String? = null,
    backlog: Int = 0,
    block: @IoDsl suspend TcpListener.() -> R,
): Outcome<R> = TODO()

/** One TCP connection alone, before its owner ends: its own report. `TcpConnection.close()` takes this shape. */
suspend fun TcpConnection.close(how: Shutdown): ShutdownReport = TODO()

/** TCP (and TLS: plaintext counts) left at the end. */
class TcpUnfinished(
    override val at: Where.Link,
    override val why: UnfinishedWhy,
    /** Never left our library: safe to send again. */
    val notSent: ByteCount,
    /** Handed to the system; whether it arrived is known only where the system shows acks. */
    val sentNoAck: Counted,
) : Unfinished

// ---------------------------------------------------------------------------------------------------------------- QUIC

suspend fun ConnectionScope.connectQuic(
    engine: QuicEngine,
    host: String,
    port: Int,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<QuicConnection> = TODO()

suspend fun <R> ConnectionScope.connectQuic(
    engine: QuicEngine,
    host: String,
    port: Int,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend QuicConnection.() -> R,
): Outcome<R> = TODO()

suspend fun <R> connectQuic(
    engine: QuicEngine,
    host: String,
    port: Int,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend QuicConnection.() -> R,
): Outcome<R> = TODO()

/** The same three forms take a [QuicPeer] (several candidates) in place of host and port; one shown. */
suspend fun ConnectionScope.connectQuic(
    engine: QuicEngine,
    peer: QuicPeer,
    alpn: Alpn,
    options: QuicOptions = QuicOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<QuicConnection> = TODO()

/** A bound QUIC server. After [stopAccepting] the port stays open for the connections it has, and refuses new ones. */
interface QuicListener {
    val port: Int

    suspend fun serve(
        group: (Accept) -> ConnectionScope = { TODO() },
        onThrow: OnThrow = OnThrow.Cut,
        onDrain: suspend QuicConnection.() -> Unit = {},
        handler: @IoDsl suspend QuicConnection.() -> Unit,
    )

    suspend fun stopAccepting()
}

suspend fun ConnectionScope.bindQuic(
    engine: QuicEngine,
    port: Int,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicOptions = QuicOptions.Default,
    host: String = ANY_ADDRESS,
    config: TransportConfig = this.config,
): Outcome<QuicListener> = TODO()

suspend fun <R> ConnectionScope.bindQuic(
    engine: QuicEngine,
    port: Int,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicOptions = QuicOptions.Default,
    host: String = ANY_ADDRESS,
    config: TransportConfig = this.config,
    block: @IoDsl suspend QuicListener.() -> R,
): Outcome<R> = TODO()

suspend fun <R> bindQuic(
    engine: QuicEngine,
    port: Int,
    alpn: Alpn,
    tls: QuicTlsConfig,
    options: QuicOptions = QuicOptions.Default,
    host: String = ANY_ADDRESS,
    config: TransportConfig = TransportConfig.Default,
    block: @IoDsl suspend QuicListener.() -> R,
): Outcome<R> = TODO()

/** Replaces `close(QuicCloseChoice)`: graceful or immediate, with this connection's own report. */
suspend fun QuicConnection.close(how: Shutdown): ShutdownReport = TODO()

/** Replaces `QuicCloseChoice.Immediate(error)`: CONNECTION_CLOSE with [error] at once. */
suspend fun QuicConnection.abort(error: QuicError): ShutdownReport = TODO()

/**
 * A stream's block with its throw policy. Returns: FIN. Cancelled before it finished: RESET_STREAM once what was written is
 * acked (or at the write deadline). Throws: [onThrow].
 */
suspend fun <R> QuicConnection.openStream(
    onThrow: StreamOnThrow,
    block: @IoDsl suspend QuicStream.() -> R,
): StreamOpen<R> = TODO()

suspend fun QuicConnection.handleStreams(
    onThrow: StreamOnThrow,
    handler: @IoDsl suspend QuicIncomingStream.() -> Unit,
): Unit = TODO()

class QuicStreamUnfinished(
    val id: Long,
    val notSent: ByteCount,
    val sentNoAck: ByteCount,
    val acked: ByteCount,
)

class QuicUnfinished(
    override val at: Where.Link,
    override val why: UnfinishedWhy,
    val streams: List<QuicStreamUnfinished>,
    /** Datagrams still in our queue: never sent. A sent datagram has no ack and is never reported. */
    val datagramsNotSent: Int,
) : Unfinished

// ---------------------------------------------------------------------------------------------------------------- HTTP

/** The HTTP/1.1 + HTTP/2 client pool, owned: replaces `Http(transport, …)` and `Http.close()`. */
fun ConnectionScope.http(
    transport: Transport,
    authority: Authority,
    buffers: BufferFactory = transport.memory,
    settings: HttpSettings = HttpSettings.Default,
): Http = TODO()

/** The pool's own end (it is a group of its owner): its connections and requests only. */
suspend fun Http.shutdown(how: Shutdown = Shutdown.Graceful()): ShutdownReport = TODO()

suspend fun ConnectionScope.connectHttp3(
    engine: QuicEngine,
    host: String,
    port: Int = 443,
    quicOptions: QuicOptions = QuicOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    maxPushId: Long = -1,
    webTransport: WebTransportUse = WebTransportUse.Off,
): Outcome<Http3Connection> = TODO()

suspend fun <R> ConnectionScope.connectHttp3(
    engine: QuicEngine,
    host: String,
    port: Int = 443,
    quicOptions: QuicOptions = QuicOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    maxPushId: Long = -1,
    webTransport: WebTransportUse = WebTransportUse.Off,
    block: suspend Http3Connection.() -> R,
): Outcome<R> = TODO()

suspend fun <R> connectHttp3(
    engine: QuicEngine,
    host: String,
    port: Int = 443,
    quicOptions: QuicOptions = QuicOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    maxPushId: Long = -1,
    webTransport: WebTransportUse = WebTransportUse.Off,
    block: suspend Http3Connection.() -> R,
): Outcome<R> = TODO()

/** An HTTP/3 server. [stopAccepting] sends GOAWAY (twice: first the largest id, then the real last one); requests finish. */
interface Http3Server {
    val port: Int

    suspend fun stopAccepting()
}

suspend fun ConnectionScope.bindHttp3(
    engine: QuicEngine,
    tls: QuicTlsConfig,
    port: Int = 0,
    host: String = ANY_ADDRESS,
    quicOptions: QuicOptions = QuicOptions.Default,
    config: TransportConfig = this.config,
    webTransport: WebTransportUse = WebTransportUse.Off,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Unit,
): Outcome<Http3Server> = TODO()

/** Each request that did not finish, at the HTTP layer of any version. */
sealed interface RequestUnfinished {
    /** No byte of it left us (or the server's GOAWAY said it was never processed): safe to send again. */
    class NotSent(
        val id: Long,
    ) : RequestUnfinished

    /** Some of it left; the server may have acted on it. */
    class SentNoAck(
        val id: Long,
        val bodySent: ByteCount,
    ) : RequestUnfinished
}

class HttpUnfinished(
    override val at: Where.Link,
    override val why: UnfinishedWhy,
    val requests: List<RequestUnfinished>,
) : Unfinished

// ---------------------------------------------------------------------------------------------------------------- WebTransport

/** Dials a new connection for the session (browser: the platform's WebTransport). */
suspend fun ConnectionScope.connectWebTransport(
    url: String,
    options: WebTransportOptions = WebTransportOptions(),
): Outcome<WebTransportSession> = TODO()

suspend fun <R> ConnectionScope.connectWebTransport(
    url: String,
    options: WebTransportOptions = WebTransportOptions(),
    block: suspend WebTransportSession.() -> R,
): Outcome<R> = TODO()

suspend fun <R> connectWebTransport(
    url: String,
    options: WebTransportOptions = WebTransportOptions(),
    block: suspend WebTransportSession.() -> R,
): Outcome<R> = TODO()

class WebTransportUnfinished(
    override val at: Where.Link,
    override val why: UnfinishedWhy,
    val streams: List<QuicStreamUnfinished>,
    val datagramsNotSent: Int,
) : Unfinished

// ---------------------------------------------------------------------------------------------------------------- Datagram link

/** Where a link sends: to anyone it names per datagram, or to one peer. */
sealed interface LinkPeer {
    data object Any : LinkPeer

    class One(
        val peer: PeerKey,
    ) : LinkPeer
}

/**
 * Opens one UDP socket at [local] as a [DatagramLink], owned. [config] gives it its observer, recording, memory and name,
 * as for TCP and QUIC.
 */
suspend fun ConnectionScope.openDatagramLink(
    local: PeerKey,
    peer: LinkPeer = LinkPeer.Any,
    config: TransportConfig = this.config,
): Outcome<DatagramLink> = TODO()

suspend fun <R> ConnectionScope.openDatagramLink(
    local: PeerKey,
    peer: LinkPeer = LinkPeer.Any,
    config: TransportConfig = this.config,
    block: suspend DatagramLink.() -> R,
): Outcome<R> = TODO()

suspend fun <R> openDatagramLink(
    local: PeerKey,
    peer: LinkPeer = LinkPeer.Any,
    config: TransportConfig = TransportConfig.Default,
    block: suspend DatagramLink.() -> R,
): Outcome<R> = TODO()

/** A link's queue at the end. Datagrams have no ack: a sent one is done. */
class LinkUnfinished(
    override val at: Where.Link,
    override val why: UnfinishedWhy,
    val notSent: Int,
) : Unfinished
