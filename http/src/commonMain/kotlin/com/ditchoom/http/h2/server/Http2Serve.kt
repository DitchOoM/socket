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
import com.ditchoom.address.Port
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InterimNotSent
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.client.Http2Alpn
import com.ditchoom.http.client.OwnerPlace
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.http.h2.RequestKind
import com.ditchoom.http.server.ContentClip
import com.ditchoom.http.server.HttpListener
import com.ditchoom.http.server.ServedConnection
import com.ditchoom.http.server.ServerRequest
import com.ditchoom.http.server.ServerResponseBody
import com.ditchoom.http.server.headWithLength
import com.ditchoom.http.server.noContentFor
import com.ditchoom.io.Begins
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.startOwed
import com.ditchoom.io.write
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.TcpSeat
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionArrival
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Goodbyes
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.OwnedEnd
import com.ditchoom.transport.Placed
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.servingApart
import com.ditchoom.transport.stoppingAfter
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlin.time.Duration

/**
 * Serves one already-accepted connection ([transport]: a link handed over after ALPN, an in-memory link of a test, a custom listener's)
 * as the HTTP/2 server role, and answers once it ended: how it ended and how many exchanges it left unanswered, or `ScopeEnded` when this
 * owner began to end first. The connection belongs to this owner: its graceful end says the two-step GOAWAY (RFC 9113 section 6.8)
 * and lets the streams in flight finish; its immediate end cuts them.
 *
 * [onRequest] runs once per well-formed request, on this owner's [TransportConfig.workers], and returns what its answer became: the only way to
 * make a [Responded] is to answer. A throw out of it resets THAT stream with INTERNAL_ERROR, never the connection. Main-thread safe:
 * nothing blocks, and the connection is pumped on [Http2ServerOptions.dispatcher].
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.serveHttp2(
    transport: Transport,
    options: Http2ServerOptions = Http2ServerOptions.Default,
    onRequest: suspend Http2ServerExchange.() -> Responded,
): Outcome<ServedConnection, Failure> {
    refusal()?.let { return Outcome.failed(it) }
    return ServedCore(transport, options, onRequest, onThrow, config.workers).serveOn(this)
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
    options: Http2ServerOptions = Http2ServerOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<HttpListener<Http2ServerExchange>, NotBound> {
    val offering =
        when (tls) {
            is TlsServerConfig -> tls.withApplicationProtocols(Http2Alpn)
            ServerTls.Plaintext -> tls
        }
    val listener = bindTcp(at, offering, config = config, onThrow = onThrow).orReturn { return Outcome.failed(it) }
    val server = ServedServer(listener, config, options, onThrow, group(config, onThrow))
    val place =
        admit(server) ?: run {
            listener.stopAccepting()
            return Outcome.failed(refusal() ?: ScopeEnded(ScopeEnd.ShutdownCalled))
        }
    server.placed(this, place)
    return Outcome.ok(server)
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
    options: Http2ServerOptions = Http2ServerOptions.Default,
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
    options: Http2ServerOptions = Http2ServerOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend HttpListener<Http2ServerExchange>.() -> R,
): Outcome<R, NotBound> = connectionScope(config, onThrow) { bindHttp2(at, tls, options, config, onThrow, block) }

/** The exchange a handler is called with: the lane's request and the answer's verbs. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class ServerExchangeHandle(
    val lane: ServerLane,
) : Http2ServerExchange {
    override val stream: H2Stream get() = lane.id
    override val kind: RequestKind get() = lane.kind
    override val request: ServerRequest = ServerRequestHandle(lane)

    override suspend fun respond(
        head: ResponseHead,
        body: @IoDsl suspend ServerResponseBody.() -> Unit,
    ): Responded {
        if (!lane.answer(head, lane)) return Responded.AlreadyAnswered(lane.responded.await())
        val content = ResponseBodyHandle(lane, ContentClip.of(lane.head.method, head))
        content.body()
        // The block's return ends the response; a block that closed it itself changes nothing.
        content.closeWrite().let { }
        return lane.responded.await()
    }

    override suspend fun respond(
        head: ResponseHead,
        content: ReadBuffer,
    ): Responded {
        val size = content.remaining()
        when (ContentClip.of(lane.head.method, head)) {
            // Nothing is written and the answer is not used up: the handler may answer again.
            ContentClip.Refuse -> if (size > 0) return Responded.NotSent(noContentFor(size.toLong()))
            // The head it would have for GET, with the length when it is known; the content is not read and stays the caller's.
            ContentClip.Drop -> {
                val sent = headWithLength(head, size.toLong(), lane.core.memory)
                try {
                    return respond(sent.head)
                } finally {
                    sent.release()
                }
            }
            ContentClip.Pass -> Unit
        }
        return respond(head) {
            if (size > 0) write(content).let { }
        }
    }

    override suspend fun respond(head: ResponseHead): Responded {
        if (!lane.answer(head, com.ditchoom.http.MessageContent.None)) return Responded.AlreadyAnswered(lane.responded.await())
        return lane.responded.await()
    }

    override suspend fun interim(head: ResponseHead): Outcome<Unit, InterimNotSent> {
        // 100 Continue is the connection's own (sent when the content is first read).
        if (head.status == com.ditchoom.http.Status.Continue) return Outcome.failed(com.ditchoom.http.StatusNotAllowedHere(head.status))
        return lane.interim(head)
    }

    @InternalHttpApi
    override suspend fun answerStreaming(head: ResponseHead): StreamedAnswer {
        if (!lane.answer(head, lane)) return StreamedAnswer.Already(Responded.AlreadyAnswered(lane.responded.await()))
        return StreamedAnswer.Begun(ServedStream(lane))
    }

    override fun reset(code: H2StreamCode): Responded {
        lane.askReset(code.code)
        return Responded.Reset(code.code)
    }

    override fun toString(): String = "Http2ServerExchange(${lane.id})"
}

/**
 * A bound HTTP/2 server. It holds the TCP listener, the group [members] its connections belong to unless `group` says otherwise (a child of the
 * binding owner, so that owner's end says GOAWAY to each), and the private owners of the accepted sockets: a socket closed before its
 * connection's goodbye would cut the streams the goodbye lets finish, so nothing ends those of [members] until every connection there has, and
 * nothing here ends the ones of another owner's connections, which end with them.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class ServedServer(
    private val listener: TcpListener,
    private val config: TransportConfig,
    private val options: Http2ServerOptions,
    override val onThrow: OnThrow,
    private val members: ConnectionScope,
) : HttpListener<Http2ServerExchange>,
    Owned {
    override val at: Where.Link = LinkNames.next("h2-server")
    override val port: Port get() = listener.port

    private val sockets = socketOwner()
    private val socketsElsewhere = socketOwner()
    private val standing = OwnerPlace()
    private val goodbyes = Goodbyes()
    private val background = CoroutineScope(SupervisorJob() + config.endWork + CoroutineName("h2-server"))

    private fun socketOwner() = ConnectionScope(CoroutineScope(SupervisorJob()), config, onThrow)

    fun placed(
        owner: ConnectionScope,
        place: Placed,
    ) {
        standing.heldBy(owner, place)
    }

    override suspend fun serve(
        group: (ConnectionArrival) -> ConnectionScope,
        handler: suspend Http2ServerExchange.() -> Responded,
    ) = background.servingApart(stop = { stopAccepting() }) {
        listener.serveSeated(on = config.endWork, seat = { arrival ->
            val owner = group(ConnectionArrival(arrival.number, arrival.at, members))
            TcpSeat(if (owner === members) sockets else socketsElsewhere, owner)
        }) { owner ->
            val core = ServedCore(transport(config), options, handler, if (owner === members) onThrow else owner.onThrow, config.workers)
            val joined =
                goodbyes.joined { said ->
                    core.sayGoodbye()
                    said.complete().let { }
                }
            try {
                core.serveOn(owner).let { }
            } finally {
                joined.dispose()
            }
        }
    }

    override suspend fun stopAccepting() {
        listener.stopAccepting()
        goodbyes.sayToAll()
        // The requests in flight finish in the background, for as long as they take: only the owner's end sets a limit, the nearer one. Then
        // this server holds nothing, and leaves its owner.
        background
            .startOwed(begins = Begins.WhileActive, work = {
                members.shutdown(Shutdown.Graceful(Duration.INFINITE)).let { }
                sockets.shutdown(Shutdown.Graceful(Duration.INFINITE)).let { }
                finished().let { }
            }) { }
            .let { }
    }

    override suspend fun drain(
        over: Duration,
        each: Shutdown.Graceful,
    ): ShutdownReport {
        listener.stopAccepting()
        return members.drain(over, each)
    }

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): OwnedEnd {
        // The listener is the owner's own member and stops accepting itself (two concurrent closes of one listener hang on Apple); the
        // owner ends the group of connections beside this, and the sockets close once each connection did.
        members.awaitEnd()
        sockets.shutdown(Shutdown.Graceful(within))
        return finished()
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): OwnedEnd {
        members.shutdown(Shutdown.Immediate)
        sockets.shutdown(Shutdown.Immediate)
        return finished()
    }

    private fun finished(): OwnedEnd = standing.over { OwnedEnd.Clean }

    override fun toString(): String = "Http2Server($at, port=$port)"
}
