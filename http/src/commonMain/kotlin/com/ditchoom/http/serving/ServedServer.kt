@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    EngineApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package com.ditchoom.http.serving

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Responded
import com.ditchoom.http.client.OwnerPlace
import com.ditchoom.http.server.HttpListener
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.io.Begins
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.tcp.ServerTls
import com.ditchoom.tcp.TcpListener
import com.ditchoom.tcp.TcpSeat
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.tcp.bindTcp
import com.ditchoom.transport.ConnectionArrival
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Goodbyes
import com.ditchoom.transport.HandlerRunner
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.Placed
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.servingApart
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlin.time.Duration

/** What one of this module's servers is, beside where it is bound: its [name] in facts, the ALPN [protocols] it offers (most preferred first), and its [links]. */
@ExperimentalHttpApi
internal class ServerKind<out E : ServerExchange>(
    val name: String,
    val protocols: List<ApplicationProtocol>,
    val links: ServedLinks<E>,
)

/** Binds a server of [kind] at [at] on this owner. Over TLS it offers [ServerKind.protocols] whatever [tls] lists. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal suspend fun <E : ServerExchange> ConnectionScope.bindServer(
    kind: ServerKind<E>,
    at: BindTo,
    tls: ServerTls,
    config: TransportConfig,
    onThrow: OnThrow,
): Outcome<HttpListener<E>, NotBound> {
    val offering =
        when (tls) {
            is TlsServerConfig -> tls.withApplicationProtocols(kind.protocols)
            ServerTls.Plaintext -> tls
        }
    val listener = bindTcp(at, offering, config = config, onThrow = onThrow).orReturn { return Outcome.failed(it) }
    return serverOn(listener, kind, config, onThrow)
}

/** A server of [kind] on this owner over [listener], which it has from now on. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal suspend fun <E : ServerExchange> ConnectionScope.serverOn(
    listener: TcpListener,
    kind: ServerKind<E>,
    config: TransportConfig,
    onThrow: OnThrow,
): Outcome<HttpListener<E>, NotBound> {
    val server = ServedServer(listener, config, kind, onThrow, group(config, onThrow))
    val place =
        admit(server) ?: run {
            listener.stopAccepting()
            return Outcome.failed(refusal() ?: ScopeEnded(ScopeEnd.ShutdownCalled))
        }
    server.placed(this, place)
    return Outcome.ok(server)
}

/**
 * A bound HTTP server. It holds the TCP listener, the group [members] its connections belong to unless `group` says otherwise (a child of the
 * binding owner, so that owner's end says GOAWAY to each), and the private owners of the accepted sockets: a socket closed before its
 * connection's goodbye would cut the streams the goodbye lets finish, so nothing ends those of [members] until every connection there has, and
 * nothing here ends the ones of another owner's connections, which end with them.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
private class ServedServer<out E : ServerExchange>(
    private val listener: TcpListener,
    private val config: TransportConfig,
    private val kind: ServerKind<E>,
    override val onThrow: OnThrow,
    private val members: ConnectionScope,
) : HttpListener<E>,
    Owned {
    override val at: Where.Link = LinkNames.next(kind.name)
    override val port: Port get() = listener.port

    private val runner = HandlerRunner(config.workers)
    private val sockets = socketOwner()
    private val socketsElsewhere = socketOwner()
    private val standing = OwnerPlace()

    /** The goodbyes of the connections [members] holds, and of those `group` gave to another owner: a drain says the second kind alone. */
    private val goodbyes = Goodbyes()
    private val goodbyesElsewhere = Goodbyes()
    private val background = CoroutineScope(SupervisorJob() + config.endWork + CoroutineName(kind.name))

    private fun socketOwner() = ConnectionScope(CoroutineScope(SupervisorJob()), config, onThrow)

    fun placed(
        owner: ConnectionScope,
        place: Placed,
    ) {
        standing.heldBy(owner, place)
    }

    override suspend fun serve(
        group: (ConnectionArrival) -> ConnectionScope,
        handler: suspend E.() -> Responded,
    ) = background.servingApart(stop = { stopAccepting() }) {
        listener.serveSeated(on = config.endWork, seat = { arrival ->
            val owner = group(ConnectionArrival(arrival.number, arrival.at, members))
            TcpSeat(if (owner === members) sockets else socketsElsewhere, owner)
        }) { owner ->
            val link = kind.links.of(this, handler, if (owner === members) onThrow else owner.onThrow, runner)
            val joined =
                (if (owner === members) goodbyes else goodbyesElsewhere).joined { said ->
                    link.sayGoodbye()
                    said.complete().let { }
                }
            try {
                link.serveOn(owner).let { }
            } finally {
                joined.dispose()
            }
        }
    }

    override suspend fun stopAccepting() {
        listener.stopAccepting()
        goodbyes.sayToAll()
        goodbyesElsewhere.sayToAll()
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
        // Its own connections hear theirs from their group, spread over [over]. Another owner's are that owner's to end, and hear it now.
        goodbyesElsewhere.sayToAll()
        return members.drain(over, each)
    }

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): ShutdownReport {
        // The listener is the owner's own member and stops accepting itself (two concurrent closes of one listener hang on Apple); the
        // owner ends the group of connections beside this, and the sockets close once each connection did.
        members.awaitEnd()
        sockets.shutdown(Shutdown.Graceful(within))
        return finished()
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): ShutdownReport {
        members.shutdown(Shutdown.Immediate)
        sockets.shutdown(Shutdown.Immediate)
        return finished()
    }

    /** May it say Confirmed? Yes: the listener holds no request of its own; each connection's unanswered requests are that connection's report. */
    private fun finished(): ShutdownReport = standing.over { ShutdownReport.Clean.Confirmed }

    override fun toString(): String = "HttpListener($at, port=$port)"
}
