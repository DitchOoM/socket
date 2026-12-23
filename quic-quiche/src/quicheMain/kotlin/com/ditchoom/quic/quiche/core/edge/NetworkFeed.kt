@file:OptIn(com.ditchoom.quic.InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.IpAddress
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.conn.CarriedCell
import com.ditchoom.quic.quiche.core.conn.NetworkChange
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.path.NextRung
import com.ditchoom.quic.quiche.core.path.PathNewsCell
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.pathKeyAt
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

    /** A move to [bind]'s address, on [network] if known, wanted at a reading that named [named], as [need] says. */
    fun migrate(
        bind: PathKey,
        prior: RttPrior,
        network: NetworkId,
        named: NetworkId,
        need: Need,
    )

    /** The socket [ticket] names has its address on [network] now: its loop takes the name, or looks at the socket ([FeedTarget.reopen] follows). */
    fun rehome(
        ticket: SocketTicket,
        network: NetworkId,
    )

    /**
     * The socket's address is on another network than the one the socket was opened on: the connection is wanted on a socket
     * of a port of its own at [bind]'s address, on [network], and keeps the socket it has until that one carries.
     */
    fun reopen(
        bind: PathKey,
        prior: RttPrior,
        network: NetworkId,
    )

    /** A fresh port on [bind]'s address for a silent path, on [network], pinned as [pin] says; [next] at the next rung. */
    fun rebind(
        bind: PathKey,
        prior: RttPrior,
        network: NetworkId,
        pin: SocketPin,
        next: NextRung,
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
        need: Need,
    ) {
        parts.migrate(bind, prior, network, named, need)
    }

    override fun rehome(
        ticket: SocketTicket,
        network: NetworkId,
    ) = parts.rehome(ticket, network)

    override fun reopen(
        bind: PathKey,
        prior: RttPrior,
        network: NetworkId,
    ) = parts.reopen(bind, prior, network)

    override fun rebind(
        bind: PathKey,
        prior: RttPrior,
        network: NetworkId,
        pin: SocketPin,
        next: NextRung,
    ) = parts.rebind(bind, prior, network, pin, next)

    override val standby: StandbyDoor get() = parts.standby

    override fun unpinned() = parts.unpinned()

    override fun end(): EdgeEnd = connection.end()
}

/**
 * Feeds the network monitor's news, and the connection's own news of its path, into [target], off the loop, as
 * [HomeWatch] judges them. Every change of the monitor's state or of the link addresses it reports is read again, with
 * the route to the peer asked afresh: the same address on another network reopens the socket there
 * ([FeedTarget.rehome]) and the connection sends from it in that pass, no fresh port asked for a silence declared before
 * the reopen; a usable network back on the same one has it send at once; a route from another address asks the
 * connection to move there ([FeedTarget.migrate]), or has it probe its socket under [OnMove.Stay]; no usable network is ridden out,
 * bounded by the idle timeout. Each time the connection declares its path silent it asks for a fresh port on the route's
 * address ([FeedTarget.rebind]), however many declarations came while the feed was busy, and the connection takes it
 * only if the path is still silent when the ask arrives.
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
    timer: FeedTimer = FeedTimer.OnClock(clock = MonotonicClock),
    bindKey: suspend (String) -> PathKey = { host -> IpAddress(host).pathKeyAt(0) },
): Job {
    // Read before the feed starts: what changes while it waits for its context is news, not where the socket opened.
    val opened = MonitorReading(monitor.state.value, monitor.linkAddresses.value)
    // What its end releases, the standby link, is taken by its first turn: a feed that never ran holds none.
    @Suppress("LAUNCH_WITHOUT_END")
    return launch(context + CoroutineName("quic-core/network")) {
        val watch = HomeWatch(onMove)
        val standby = StandbyWatch(target.standby, timer)
        var judged = opened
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
            merge(readings.map(FeedInput::Reading), woken, standby.returns.dues().map(FeedInput::Due)).collect { input ->
                standby.take(this, target, poke)
                when (input) {
                    is FeedInput.Reading -> {
                        val was = judged.state
                        judged = input.reading
                        when (val state = judged.state) {
                            is NetworkState.Unknown -> Unit
                            is NetworkState.Offline -> if (watch.offline() == HomeStep.Gone) target.network(NetworkChange.Gone)
                            is NetworkState.Up -> {
                                val now = Judged(judged, routeSource(), target.carried.read())
                                // On the standby link, addresses that change under an unchanged state are the return
                                // schedule's to weigh: they flap on their own, and each would ask the way back again.
                                if (now.carried.pin is SocketPin.Default || state != was) {
                                    val step = watch.up(state.id, now.source, now.carried)
                                    target.act(step, now, bindKey)
                                    // The reopen answers the silence of the socket it replaces: a fresh port asked
                                    // beside it would race it, and move the connection off the port it keeps.
                                    if (step == HomeStep.Rehome) standby.reopened(target.news.told().silences)
                                }
                            }
                        }
                    }
                    is FeedInput.Woken -> Unit
                    is FeedInput.Due ->
                        when (standby.returns.due(input.armed)) {
                            Due.Stale -> Unit
                            Due.Ask -> target.returnAsked(judged, routeSource, bindKey)
                        }
                }
                val told = target.news.told()
                val carried = target.carried.read()
                when (val onto = standby.onto(told, carried, target)) {
                    is Onto.Standby -> {
                        val then = defaultRung(Judged(judged, routeSource(), carried), bindKey)
                        target.rebind(standbyBind(carried.local), priorOf(onto.pin.id), onto.pin.id, onto.pin, then)
                    }
                    is Onto.DefaultRoute -> {
                        // A silence the watch could not act on (no network, no route) is asked about again with each
                        // input, until the network it waits for is back or the path answers: the connection declares a
                        // run silent only once.
                        val now = Judged(judged, routeSource(), carried)
                        val step = watch.silent(now.source)
                        if (step == HomeStep.Rebind) standby.rebound(told.silences)
                        target.act(step, now, bindKey)
                    }
                    is Onto.Nothing -> Unit
                }
                val after = target.carried.read()
                standby.settle(after)
                standby.returns.reconcile(judged.state, after)
            }
        } finally {
            standby.release()
        }
    }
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
