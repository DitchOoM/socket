@file:OptIn(com.ditchoom.socket.quic.InternalQuicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.LinkAddresses
import com.ditchoom.socket.NetworkMonitor
import com.ditchoom.socket.NetworkState
import com.ditchoom.socket.networkId
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.RouteSource
import com.ditchoom.socket.quic.core.conn.Carried
import com.ditchoom.socket.quic.core.conn.CarriedCell
import com.ditchoom.socket.quic.core.conn.HandshakeRule
import com.ditchoom.socket.quic.core.conn.NetworkChange
import com.ditchoom.socket.quic.core.path.PathNews
import com.ditchoom.socket.quic.core.path.PathNewsCell
import com.ditchoom.socket.quic.core.time.RttPrior
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.quic.core.udp.SocketTicket
import com.ditchoom.socket.quic.toPathKey
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.udp.UdpSocket
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/** What a client's network feed acts on: the connection it tells, and the cells it reads. */
internal interface FeedTarget {
    /** What the connection's silence watch says of its path. */
    val news: PathNewsCell

    /** Which socket carries the connection, as its loop publishes it. */
    val carried: CarriedCell

    fun network(change: NetworkChange)

    /** A move to [bind]'s address, on [network] if known, wanted at a reading that named [named]. */
    fun migrate(
        bind: PathKey,
        prior: RttPrior,
        network: NetworkId,
        named: NetworkId,
    )

    fun rehome(
        ticket: SocketTicket,
        network: NetworkId,
    )

    /** A fresh port on [bind]'s address for a silent path, on [network], pinned as [pin] says. */
    fun rebind(
        bind: PathKey,
        prior: RttPrior,
        network: NetworkId,
        pin: SocketPin,
    )

    /** Whether the standby link can be held and changed for this connection, and the caller's asks of it. */
    val standby: StandbyDoor get() = StandbyDoor.Shut

    /** The standby link was let go: a move onto it not yet carrying is given up. */
    fun unpinned() = Unit

    /** Whether the connection has ended. */
    fun end(): EdgeEnd = EdgeEnd.Open
}

/** A core client's [FeedTarget]: its network news goes through the [connection], its moves through its [parts]. */
internal class ClientFeed(
    private val connection: CoreConnection,
    private val parts: ClientParts,
) : FeedTarget {
    override val news: PathNewsCell get() = parts.news
    override val carried: CarriedCell get() = parts.carried

    override fun network(change: NetworkChange) = connection.network(change)

    // The feed only rides owned sockets, so the answer is always Asked; a lent ride has no feed.
    override fun migrate(
        bind: PathKey,
        prior: RttPrior,
        network: NetworkId,
        named: NetworkId,
    ) {
        parts.migrate(bind, prior, network, named)
    }

    override fun rehome(
        ticket: SocketTicket,
        network: NetworkId,
    ) = parts.rehome(ticket, network)

    override fun rebind(
        bind: PathKey,
        prior: RttPrior,
        network: NetworkId,
        pin: SocketPin,
    ) = parts.rebind(bind, prior, network, pin)

    override val standby: StandbyDoor get() = parts.standby

    override fun unpinned() = parts.unpinned()

    override fun end(): EdgeEnd = connection.end()
}

/**
 * Feeds the network monitor's news, and the connection's own news of its path, into [target], off the loop, as
 * [HomeWatch] judges them. Every change of the monitor's state or of the link addresses it reports is read again, with
 * the route to the peer asked afresh: the same address on another network reopens the socket there
 * ([FeedTarget.rehome]) and the connection sends from it in that pass; a usable network back on the same one has it
 * send at once; a route from another address asks the connection to move there ([FeedTarget.migrate]), or ends it
 * under [OnMove.End]; no usable network is ridden out, bounded by the idle timeout. Each time the connection declares
 * its path silent it asks for a fresh port on the route's address ([FeedTarget.rebind]), however many declarations
 * came while the feed was busy, and the connection takes it only if the path is still silent when the ask arrives.
 * Where the socket is, the feed reads at each input from what its loop publishes ([FeedTarget.carried]), which wakes it
 * at each change. While the caller asks for a standby link ([FeedTarget.standby]) the feed holds it ([StandbyWatch]):
 * a silence moves onto it through the same rebind, its socket pinned to it, and while it carries the default route is
 * asked again on the return schedule, each wait from [timer]; the hold is released when the caller lets it go or the
 * feed ends with its connection. It runs on [context]: the [setupLane], as its route probes and socket moves block, or
 * the thread of a test that drives the loop on virtual time, which also reads the address to move to without leaving
 * that thread ([bindKey]).
 */
internal fun CoroutineScope.feedNetwork(
    monitor: NetworkMonitor,
    target: FeedTarget,
    routeSource: suspend () -> RouteSource,
    onMove: OnMove,
    context: CoroutineContext = setupLane,
    timer: FeedTimer = FeedTimer.Monotonic,
    bindKey: suspend (String) -> PathKey = { host -> UdpSocket.resolve(host, 0).toPathKey() },
): Job {
    // Read before the feed starts: what changes while it waits for its context is news, not where the socket opened.
    val opened = MonitorReading(monitor.state.value, monitor.linkAddresses.value)
    return launch(context + CoroutineName("quic-core/network")) {
        val watch = HomeWatch(onMove)
        val standby = StandbyWatch(target.standby, timer)
        var judged = opened
        var silences = 0L
        val readings = combine(monitor.state, monitor.linkAddresses, ::MonitorReading).dropWhile { it == opened }
        val woken =
            flow {
                while (true) {
                    val wake = target.news.wake
                    wake.pending.receive()
                    emit(FeedInput.Woken)
                }
            }
        val poke: () -> Unit = { target.news.wake.poke() }
        try {
            standby.take(this, target, poke)
            merge(readings.map(FeedInput::Reading), woken, standby.dues().map(FeedInput::Due)).collect { input ->
                standby.take(this, target, poke)
                when (input) {
                    is FeedInput.Reading -> {
                        judged = input.reading
                        when (val state = judged.state) {
                            is NetworkState.Unknown -> Unit
                            is NetworkState.Offline -> if (watch.offline() == HomeStep.Gone) target.network(NetworkChange.Gone)
                            is NetworkState.Up -> {
                                val now = Judged(judged, routeSource(), target.carried.read())
                                target.act(watch.up(state.id, now.source, now.carried), now, bindKey)
                            }
                        }
                    }
                    is FeedInput.Woken -> Unit
                    is FeedInput.Due ->
                        when (standby.due(input.armed)) {
                            StandbyWatch.Due.Stale -> Unit
                            StandbyWatch.Due.Ask -> target.returnAsked(judged, routeSource, bindKey)
                        }
                }
                val told = target.news.told()
                val carried = target.carried.read()
                when (val onto = standby.onto(told, carried)) {
                    is Onto.Standby -> {
                        silences = told.silences
                        target.rebind(standbyBind(carried.local), priorOf(onto.pin.id), onto.pin.id, onto.pin)
                    }
                    is Onto.DefaultRoute ->
                        // A silence the watch could not act on (no network, no route) is asked about again with each
                        // input, until the network it waits for is back or the path answers: the connection declares a
                        // run silent only once.
                        if (told.news is PathNews.Silent && told.silences != silences) {
                            val now = Judged(judged, routeSource(), carried)
                            val step = watch.silent(now.source)
                            if (step == HomeStep.Rebind) silences = told.silences
                            target.act(step, now, bindKey)
                        }
                }
                standby.reconcile(judged, target.carried.read())
            }
        } finally {
            standby.release()
        }
    }
}

/** The return schedule fell due: the default route the platform names is asked, from a second socket. */
private suspend fun FeedTarget.returnAsked(
    judged: MonitorReading,
    routeSource: suspend () -> RouteSource,
    bindKey: suspend (String) -> PathKey,
) {
    if (judged.state !is NetworkState.Up) return
    val now = Judged(judged, routeSource(), carried.read())
    when (now.source) {
        is RouteSource.Resolved -> act(HomeStep.Migrate, now, bindKey)
        is RouteSource.PlatformAssigned, is RouteSource.Unresolved -> Unit
    }
}

private fun priorOf(network: NetworkId): RttPrior = RttPrior(HandshakeRule.priorOf(linkClassOf(network)))

/** One reading of the monitor, the route to the peer asked for it, and the socket that carried as it was read. */
private class Judged(
    val reading: MonitorReading,
    val source: RouteSource,
    val carried: Carried,
)

/**
 * What [step] asks of the connection: a move toward the address [now]'s route leaves from, on the network that carries
 * it; a rehome of the socket that carried as [now] was read, on the network [now] names.
 */
private suspend fun FeedTarget.act(
    step: HomeStep,
    now: Judged,
    bindKey: suspend (String) -> PathKey,
) {
    val named = now.reading.state.networkId
    val prior = RttPrior(HandshakeRule.priorOf(linkClassOf(named)))
    when (step) {
        HomeStep.Stay -> Unit
        HomeStep.Usable -> network(NetworkChange.Usable)
        HomeStep.Gone -> network(NetworkChange.Gone)
        HomeStep.Moved -> network(NetworkChange.Moved)
        HomeStep.Migrate -> towardRoute(now, bindKey) { bind, network -> migrate(bind, prior, network, named) }
        HomeStep.Rehome -> rehome(now.carried.ticket, named)
        HomeStep.Rebind -> towardRoute(now, bindKey) { bind, network -> rebind(bind, prior, network, SocketPin.Default) }
    }
}

/** Asks [ask] for a socket on the address [now]'s route leaves from, on the link the monitor says carries it. */
private suspend inline fun towardRoute(
    now: Judged,
    bindKey: suspend (String) -> PathKey,
    ask: (PathKey, NetworkId) -> Unit,
) {
    val host = towardOf(now.source, now.carried)
    ask(bindKey(host), homeOf(host, now.reading.links, now.reading.state.networkId))
}

/** What the feed reads next: the monitor, or the connection's cells once it is woken. */
private sealed interface FeedInput {
    class Reading(
        val reading: MonitorReading,
    ) : FeedInput

    data object Woken : FeedInput

    /** The return schedule's wake that [armed] set fell due. */
    class Due(
        val armed: StandbyReturn,
    ) : FeedInput
}

/** One reading of a network monitor: its state and the addresses its links carry. */
internal data class MonitorReading(
    val state: NetworkState,
    val links: LinkAddresses,
)
