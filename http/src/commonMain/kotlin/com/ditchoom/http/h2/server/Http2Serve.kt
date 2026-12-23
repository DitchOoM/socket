@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package com.ditchoom.http.h2.server

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.client.Http2Alpn
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.http.h2.RequestKind
import com.ditchoom.http.server.ContentClip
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
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.bindTcp
import com.ditchoom.tcp.transport
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.OwnedEnd
import com.ditchoom.transport.Placed
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration

/**
 * Serves one already-accepted connection ([transport]: a link handed over after ALPN, an in-memory link of a test, a custom listener's)
 * as the HTTP/2 server role, and answers once it ended: how it ended and how many exchanges it left unanswered, or `ScopeEnded` when this
 * owner began to end first. The connection belongs to this owner: its graceful end says the two-step GOAWAY (RFC 9113 section 6.8)
 * and lets the streams in flight finish; its immediate end cuts them.
 *
 * [onRequest] runs once per well-formed request, on [Http2ServerOptions.workers], and returns what its answer became: the only way to
 * make a [Responded] is to answer. A throw out of it resets THAT stream with INTERNAL_ERROR, never the connection. Main-thread safe:
 * nothing blocks, and the connection is pumped on [Http2ServerOptions.dispatcher].
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.serveHttp2(
    transport: Transport,
    options: Http2ServerOptions = Http2ServerOptions.Default,
    onRequest: suspend Http2ServerExchange.() -> Responded,
): Outcome<ServedConnection> {
    refusal()?.let { return Outcome.failed(it) }
    val core = ServedCore(transport, options, onRequest, onThrow)
    if (!core.takenOnto(this)) return Outcome.failed(refusal() ?: ScopeEnded(ScopeEnd.ShutdownCalled))
    return Outcome.ok(core.serve())
}

/**
 * Binds a TCP server at [at] whose every accepted connection speaks HTTP/2: TLS with ALPN `h2` ([Http2Security.Tls]), or cleartext with
 * prior knowledge ([Http2Security.Cleartext]). Answers the server, or why nothing is bound. The server belongs to this owner: its
 * shutdown stops it accepting and ends every connection with the two-step GOAWAY. As [serveHttp2] for each connection.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend fun ConnectionScope.bindHttp2(
    security: Http2Security,
    at: BindTo = BindTo.Ephemeral,
    options: Http2ServerOptions = Http2ServerOptions.Default,
    config: TransportConfig = this.config,
    onRequest: suspend Http2ServerExchange.() -> Responded,
): Outcome<Http2Server> {
    refusal()?.let { return Outcome.failed(it) }
    val tls =
        when (security) {
            is Http2Security.Tls -> security.config.withApplicationProtocols(Http2Alpn)
            Http2Security.Cleartext -> ServerTls.Plaintext
        }
    val listener = bindTcp(at, config = config, onThrow = onThrow, tls = tls).orReturn { return Outcome.failed(it) }
    val server = ServedServer(listener, config, options, onRequest, onThrow, this.group(config))
    val place =
        admit(server) ?: run {
            listener.stopAccepting()
            return Outcome.failed(refusal() ?: ScopeEnded(ScopeEnd.ShutdownCalled))
        }
    server.placed(this, place)
    server.start()
    return Outcome.ok(server)
}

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

    override suspend fun interim(head: ResponseHead): Outcome<Unit> {
        // 100 Continue is the connection's own (sent when the content is first read).
        if (head.status == com.ditchoom.http.Status.Continue) return Outcome.failed(com.ditchoom.http.StatusNotAllowedHere(head.status))
        val answer = CompletableDeferred<Outcome<Unit>>()
        lane.interim.store(InterimAsk.Head(head, answer))
        lane.pipe.wake()
        return answer.await()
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
 * A bound HTTP/2 server. It holds three things: the TCP listener, the group [members] its connections belong to (a child of the binding
 * owner, so that owner's end says GOAWAY to each), and the private owner of the accepted sockets, which nothing ends until every
 * connection has: a socket closed before its connection's goodbye would cut the streams the goodbye lets finish.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class ServedServer(
    private val listener: TcpListener,
    private val config: TransportConfig,
    private val options: Http2ServerOptions,
    private val handler: suspend Http2ServerExchange.() -> Responded,
    override val onThrow: OnThrow,
    private val members: ConnectionScope,
) : Http2Server,
    Owned {
    override val at: Where.Link = LinkNames.next("h2-server")
    override val port: Port get() = listener.port

    private val sockets = ConnectionScope(CoroutineScope(SupervisorJob()), config, onThrow)
    private val serving = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val held = AtomicReference<Placement>(Placement.Nowhere)

    private sealed interface Placement {
        object Nowhere : Placement

        class Held(
            val owner: ConnectionScope,
            val place: Placed,
        ) : Placement
    }

    fun placed(
        owner: ConnectionScope,
        place: Placed,
    ) {
        held.store(Placement.Held(owner, place))
    }

    fun start() {
        serving.launch {
            listener.serve(group = { sockets }) {
                val transport = this.transport(config)
                val core = ServedCore(transport, options, handler, onThrow)
                if (core.takenOnto(members)) core.serve().let { }
            }
        }
    }

    override suspend fun stopAccepting() {
        listener.stopAccepting()
        // The goodbye of every connection is under way, in the background, bounded as a graceful shutdown is.
        // A server that ended meanwhile has said it already.
        serving.startOwed(begins = Begins.WhileActive, work = { members.shutdown().let { } }) { }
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

    private fun finished(): OwnedEnd {
        serving.cancel()
        val was = held.exchange(Placement.Nowhere)
        if (was is Placement.Held) was.owner.leave(was.place)
        return OwnedEnd.Clean
    }

    override fun toString(): String = "Http2Server($at, port=$port)"
}
