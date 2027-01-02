package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.IpAddress
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.network.networkId
import com.ditchoom.quic.QuicStaysBecause
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.conn.CarriedCell
import com.ditchoom.quic.quiche.core.loop.Telling
import com.ditchoom.quic.quiche.core.path.HopesForNews
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.path.NextRung
import com.ditchoom.quic.quiche.core.path.PathNewsCell
import com.ditchoom.quic.quiche.core.path.Told
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.sameNetwork
import com.ditchoom.quic.quiche.hostLiteral
import com.ditchoom.quic.quiche.peerKeyAt
import com.ditchoom.transport.network.CarryingEnd
import com.ditchoom.transport.network.IntoVpn
import com.ditchoom.transport.network.RouteChoice
import com.ditchoom.transport.network.RouteEvent
import com.ditchoom.transport.network.RouteLeads
import com.ditchoom.transport.network.RouteOrder
import com.ditchoom.transport.network.Seat
import com.ditchoom.transport.network.Spread
import com.ditchoom.transport.network.StandbyNow
import com.ditchoom.transport.network.Turn
import com.ditchoom.transport.network.defaultRouteOf
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.filter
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
        bind: PeerKey,
        prior: RttPrior,
        network: NetworkId,
        named: NetworkId,
        need: Need,
    )

    /** The socket [ticket] names has its address on [network] now: its loop takes the name, or looks at the socket ([FeedTarget.reopen] follows). */
    fun rehome(
        ticket: SocketTicket,
        network: NetworkId,
        telling: Telling,
    )

    /**
     * The socket's address is on another network than the one the socket was opened on: the connection is wanted on a socket
     * of a port of its own at [bind]'s address, on [network], and keeps the socket it has until that one carries.
     */
    fun reopen(
        bind: PeerKey,
        prior: RttPrior,
        network: NetworkId,
    )

    /** A fresh port on [bind]'s address for a silent path, on [network], pinned as [pin] says; [next] at the next rung. */
    fun rebind(
        bind: PeerKey,
        prior: RttPrior,
        network: NetworkId,
        pin: SocketPin,
        next: NextRung,
    )

    /**
     * The route to the peer leaves from [bind]'s address on [network], where the socket [ticket] names is: the connection stays on it, and
     * gives up a move it was asked to make elsewhere. The monitor names [named].
     */
    fun stays(
        ticket: SocketTicket,
        bind: PeerKey,
        prior: RttPrior,
        network: NetworkId,
        named: NetworkId,
    )

    /** The caller keeps the network [pin] names attached, and nothing asks for it yet: a path at [bind]'s address there may be opened ahead. */
    fun ahead(
        bind: PeerKey,
        prior: RttPrior,
        pin: SocketPin.Network,
    ) = Unit

    /** Whether the connection may go around a VPN. */
    val around: AroundVpn

    /** When it moves into a VPN that came up beside it. */
    val into: IntoVpn

    /** How long the pauses between the tries of the way back are. */
    val spread: Spread

    /** Whether the standby link can be held and changed for this connection, and the caller's asks of it. */
    val standby: StandbyDoor get() = StandbyDoor.Shut(QuicStaysBecause.ServerSide)

    /** The standby link was let go: a move onto it not yet carrying is given up. */
    fun unpinned() = Unit

    /** The connection is on the network [on], and the platform's route to its peer leads [leads]: a VPN that came up beside it is told. */
    fun standsOn(
        on: NetworkId,
        leads: RouteLeads,
    ) = Unit

    /** Whether the connection has ended. */
    fun end(): EdgeEnd = EdgeEnd.Open
}

/** One look at a connection's path: the socket [carried] is at least as new as the news [told]. */
internal class Look(
    val told: Told,
    val carried: Carried,
)

/**
 * The news first, then the socket. The loop names a second socket before the path over it can be called answering, so news of a path is never read beside a socket older than it: a radio is not let go for an answer that came over it.
 */
internal fun FeedTarget.look(): Look {
    val told = news.told()
    return Look(told, carried.read())
}

/** A core client's [FeedTarget]: its network news goes through the [connection], its moves through its [parts]. */
internal class ClientFeed(
    private val connection: CoreConnection,
    private val parts: ClientParts,
) : FeedTarget {
    override val news: PathNewsCell get() = parts.news
    override val carried: CarriedCell get() = parts.carried

    override val spread: Spread get() = parts.spread

    override val around: AroundVpn get() = parts.around

    override val into: IntoVpn get() = parts.into

    override fun network(change: NetworkChange) = connection.network(change)

    // The feed only rides owned sockets, so the answer is always Asked; a lent ride has no feed.
    override fun migrate(
        bind: PeerKey,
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
        telling: Telling,
    ) = parts.rehome(ticket, network, telling)

    override fun reopen(
        bind: PeerKey,
        prior: RttPrior,
        network: NetworkId,
    ) = parts.reopen(bind, prior, network)

    override fun stays(
        ticket: SocketTicket,
        bind: PeerKey,
        prior: RttPrior,
        network: NetworkId,
        named: NetworkId,
    ) = parts.stays(ticket, bind, prior, network, named)

    override fun rebind(
        bind: PeerKey,
        prior: RttPrior,
        network: NetworkId,
        pin: SocketPin,
        next: NextRung,
    ) = parts.rebind(bind, prior, network, pin, next)

    override fun ahead(
        bind: PeerKey,
        prior: RttPrior,
        pin: SocketPin.Network,
    ) = parts.ahead(bind, prior, pin)

    override val standby: StandbyDoor get() = parts.standby

    override fun unpinned() = parts.unpinned()

    override fun standsOn(
        on: NetworkId,
        leads: RouteLeads,
    ) = parts.standsOn(on, leads)

    override fun end(): EdgeEnd = connection.end()
}

/**
 * Feeds the network monitor's news, and the connection's own news of its path, into [target], off the loop, as
 * [HomeWatch] judges them. Every change of the monitor's state or of the link addresses it reports is read again, with
 * the route to the peer asked afresh, once for each thing heard ([FeedRoute]): the same address on another network reopens the socket there
 * ([FeedTarget.rehome]) and the connection sends from it in that pass, no fresh port asked for a silence declared before
 * the reopen; a usable network back on the same one has it send at once; a route from another address asks the
 * connection to move there ([FeedTarget.migrate]), or has it probe its socket under [OnMove.Stay]; a route back on the socket that carries
 * takes such an ask back ([FeedTarget.stays]), and a socket that lands after that is judged against the last reading; no usable network is ridden out,
 * bounded by the idle timeout. Each time the connection declares its path silent it asks for a fresh port on the route's
 * address ([FeedTarget.rebind]), however many declarations came while the feed was busy, and the connection takes it
 * only if the path is still silent when the ask arrives. Whatever else the platform says while the path is silent has the
 * connection probe it once ([RouteEvent.Hint]); a path moved to and not heard yet counts as silent there.
 * Where the socket is, the feed reads at each input from what its loop publishes ([FeedTarget.carried]), which wakes it
 * at each change. While the caller asks for a standby link, or once an answer is late, ([FeedTarget.standby]) the feed holds it ([StandbyWatch]):
 * a silence moves onto it through the same rebind, its socket pinned to it, and while it carries the default route is
 * asked again on the return schedule, each wait from [timer]; the hold is released when the caller lets it go or the
 * feed ends with its connection. It runs on [context]: the [setupLane], as its route probes and socket moves block, or
 * the thread of a test that drives the loop on virtual time, which also reads the address to move to without leaving
 * that thread ([bindKey]).
 *
 * Known limits. Where the platform reports no addresses (Linux, the JVM), a split tunnel (a VPN that leaves the peer out) is a change of the
 * name with the route where it was, and with [AroundVpn.Allowed] the feed cannot tell it from a move: the socket is reopened on the tunnel's name, and back when the
 * tunnel goes, two moves for no change. Where two networks give out one address while the socket is being opened, which of them it is on is
 * known only from the name, and the silence of its path is the only thing that can say it is the other.
 */
internal fun CoroutineScope.feedNetwork(
    monitor: NetworkMonitor,
    target: FeedTarget,
    routeSource: suspend (RouteQuestion) -> RouteSource,
    onMove: OnMove,
    /** What the monitor had said before the connection's socket was opened. */
    opened: Heard,
    context: CoroutineContext = setupLane,
    timer: FeedTimer,
    bindKey: suspend (String) -> PeerKey = ::hostBindKey,
): Job {
    // What the monitor said from the socket's opening on is news, also where it says now what it said then, for it may stand for an address
    // that changed; unless its links have the socket's address on the network it names: there is nothing to ask then. A first reading that
    // names another network than the socket's is news, as when there was no name for that one yet.
    val heardFirst = monitor.observationCount.value
    // What its end releases, the standby link, is taken by its first turn: a feed that never ran holds none.
    @Suppress("LAUNCH_WITHOUT_END")
    return launch(context + CoroutineName("quic-core/network")) {
        val watch = HomeWatch(onMove)
        val first = CarryingEnd(SocketTicket.FIRST.value.toLong(), opened.reading.state.networkId, Seat.Platform)
        val choice = RouteChoice(QUIC_PAUSES, Turn.OnMyOwn, target.spread, target.around, first, opened.reading.state, target.into)
        val poke: () -> Unit = { target.news.wake.poke() }
        val standby = StandbyWatch(target, timer, this, choice, poke)
        val route = FeedRoute(monitor, routeSource)
        var judged = opened.reading
        var heard = heardFirst
        // The route to the peer as it was last asked for a reading: what says whether a VPN is beside the socket or carries other addresses only.
        var routed: RouteSource = RouteSource.PlatformAssigned
        val readings =
            combine(monitor.state, monitor.linkAddresses, ::MonitorReading).dropWhile {
                val carried = target.carried.read()
                it == opened.reading &&
                    it.state.networkId.sameNetwork(carried.network) &&
                    (monitor.observationCount.value == opened.observations || carried.isHeldIn(it.links))
            }
        val due = DueWait(this, timer, poke)
        val woken =
            flow {
                while (true) {
                    val wake = target.news.wake
                    wake.pending.receive()
                    due.taken { emit(FeedInput.Due(RouteQuestion())) }
                    emit(FeedInput.Woken(RouteQuestion()))
                }
            }
        // What the platform says without another reading only matters to a path that does not answer, and the feed is not woken for it otherwise.
        val said =
            monitor.observationCount
                .filter { target.news.told().hopes == HopesForNews.Yes }
                .map(FeedInput::Said)
        try {
            standby.take(defaultRouteOf(judged.state))
            merge(readings.map(FeedInput::Reading), said, woken).collect { input ->
                val was = judged.state
                judged =
                    when (input) {
                        is FeedInput.Reading -> input.reading
                        is FeedInput.Woken, is FeedInput.Said, is FeedInput.Due -> judged
                    }
                val default = defaultRouteOf(judged.state)
                standby.take(default)
                target.lookFor(choice, judged, timer)
                when (input) {
                    is FeedInput.Reading -> {
                        heard = monitor.observationCount.value
                        var step = HomeStep.Stay
                        if (judged.state != was) standby.renewed()
                        when (val state = judged.state) {
                            is NetworkState.Unknown -> Unit
                            is NetworkState.Offline -> if (watch.offline() == HomeStep.Gone) target.network(NetworkChange.Gone)
                            is NetworkState.Up -> {
                                val now = Judged(judged, route.asked(input.question), target.carried.read())
                                routed = now.source
                                // On the standby link, addresses that change under an unchanged state are the return
                                // schedule's to weigh: they flap on their own, and each would ask the way back again.
                                if (now.carried.pin is SocketPin.Default || state != was) {
                                    step = watch.up(state.id, now.source, now.carried, judged.links)
                                    val found = watch.found(step, state.id, now.source, now.carried)
                                    if (found is Found.At) {
                                        val order =
                                            choice.on(
                                                timer.time(),
                                                RouteEvent.Found(
                                                    now.carried.end,
                                                    found.where,
                                                ),
                                            )
                                        if (order is RouteOrder.Stay) target.stays(now)
                                    }
                                    step = step.besideVpn(choice.homeward, now.source)
                                    target.act(step, now, choice.homeward, bindKey)
                                    // The reopen answers the silence of the socket it replaces: a fresh port asked
                                    // beside it would race it, and move the connection off the port it keeps.
                                    if (step == HomeStep.Rehome) choice.on(timer.time(), RouteEvent.Replaced(target.news.told().silences))
                                }
                            }
                        }
                        // Every other step sends on its own.
                        if (step == HomeStep.Stay) target.hinted(choice, judged, judged.state, timer)
                    }
                    is FeedInput.Said ->
                        if (input.count > heard) {
                            heard = input.count
                            // The monitor's own state: its reading may still be on its way here.
                            target.hinted(choice, judged, monitor.state.value, timer)
                        }
                    is FeedInput.Woken -> {
                        val state = judged.state
                        if (state is NetworkState.Up && watch.judgesLandings() && choice.isUnjudged) {
                            // The socket that landed is news, and the route is not: what the platform said last was asked about.
                            val now = Judged(judged, route.standing(input.question), target.carried.read())
                            val home = choice.homeIs
                            val landed = watch.landed(home, state.id, now.source, now.carried, judged.links)
                            val found = watch.foundLanded(home, landed, state.id, now.source, now.carried)
                            if (found is Found.At) {
                                choice.on(
                                    timer.time(),
                                    RouteEvent.Arrived(now.carried.end, found.where),
                                )
                            }
                            val step = landed.besideVpn(choice.homeward, now.source)
                            target.act(step, now, choice.homeward, bindKey)
                            if (step == HomeStep.Rehome) choice.on(timer.time(), RouteEvent.Replaced(target.news.told().silences))
                        }
                    }
                    is FeedInput.Due ->
                        while (true) {
                            when (val order = choice.on(timer.time(), RouteEvent.Time)) {
                                is RouteOrder.CarryHome -> target.returnAsked(judged, order.why, { route.asked(input.question) }, bindKey)
                                is RouteOrder.Ask -> target.probed(monitor.state.value)
                                is RouteOrder.Nothing, is RouteOrder.Stay, is RouteOrder.Drop, is RouteOrder.Tell,
                                is RouteOrder.CarryBeside, is RouteOrder.Renew,
                                -> break
                            }
                        }
                }
                val look = target.lookFor(choice, judged, timer)
                val carried = look.carried
                val on = networkOf(carried, judged.state.networkId)
                standby.reach(look.told, carried, default, on)
                val attached = standby.attached(look, default, on)
                when (val order = choice.next()) {
                    is RouteOrder.CarryBeside ->
                        if (attached is StandbyNow.Attached) {
                            val then = defaultRung(Judged(judged, route.asked(input.question), carried), bindKey)
                            val pin = SocketPin.Network(attached.network, attached.pin)
                            target.rebind(standbyBind(carried.local), priorOf(pin.id), pin.id, pin, then)
                        }
                    is RouteOrder.Renew -> {
                        // A silence the watch could not act on (no network, no route) is asked about again with each
                        // input, until the network it waits for is back or the path answers: the connection declares a
                        // run silent only once.
                        val now = Judged(judged, route.asked(input.question), carried)
                        val step = watch.silent(now.source)
                        if (step == HomeStep.Rebind) choice.on(timer.time(), RouteEvent.Renewed(order.stop))
                        target.act(step, now, choice.homeward, bindKey)
                    }
                    is RouteOrder.Nothing, is RouteOrder.Stay, is RouteOrder.Drop, is RouteOrder.Ask, is RouteOrder.CarryHome -> Unit
                    is RouteOrder.Tell -> Unit // QUIC goes by itself and never says that anything is untold
                }
                standby.ahead(attached, carried)
                val after = target.lookFor(choice, judged, timer)
                val onNow = networkOf(after.carried, judged.state.networkId)
                standby.settle(after, default, onNow)
                target.standsOn(onNow, after.carried.leadsOf(routed))
                due.follow(choice.wake())
            }
        } finally {
            standby.release()
        }
    }
}

/** Whether [links] say that the network of this socket has its address. */
private fun Carried.isHeldIn(links: LinkAddresses): Boolean = links.holdersOf(local.hostLiteral()).any { it.sameNetwork(network) }

/** What the feed reads next: the monitor, or the connection's cells once it is woken. */
private sealed class FeedInput(
    /**
     * The one question of the route it may need, made as it is heard and not as it is acted on: a word of the platform that
     * reaches many connections is heard by all of them before the first asks, and one answer serves them ([RouteAnswers]).
     */
    val question: RouteQuestion = RouteQuestion(),
) {
    class Reading(
        val reading: MonitorReading,
    ) : FeedInput()

    class Woken(
        question: RouteQuestion,
    ) : FeedInput(question)

    /** The platform reported its network for the [count]th time, whether or not anything it names changed. */
    class Said(
        val count: Long,
    ) : FeedInput()

    /** The time came that the choice of routes wanted to hear of. */
    class Due(
        question: RouteQuestion,
    ) : FeedInput(question)
}

/** A look at the connection, which [choice] is told before it is asked anything: [judged] is the last reading. */
private fun FeedTarget.lookFor(
    choice: RouteChoice,
    judged: MonitorReading,
    timer: FeedTimer,
): Look {
    val look = look()
    val named = judged.state.networkId
    choice.on(timer.time(), RouteEvent.Look(carrierOf(look.carried, named), answersOf(look.told), judged.state))
    return look
}

/** The platform, whose network is [state], said something: a path that does not answer is probed for it, as often as [choice] lets it. */
private fun FeedTarget.hinted(
    choice: RouteChoice,
    judged: MonitorReading,
    state: NetworkState,
    timer: FeedTimer,
) {
    if (state !is NetworkState.Up) return
    lookFor(choice, judged, timer)
    if (choice.on(timer.time(), RouteEvent.Hint) is RouteOrder.Ask) probed(state)
}

/** One reading of a network monitor: its state and the addresses its links carry. */
internal data class MonitorReading(
    val state: NetworkState,
    val links: LinkAddresses,
)

/** What a monitor has said by one moment: its [reading], and how many times it has spoken. */
internal class Heard(
    val reading: MonitorReading,
    val observations: Long,
)

/** What this monitor has said so far. */
internal fun NetworkMonitor.heardSoFar(): Heard {
    // The count first: what is said after it is then news, also where the reading already has it.
    val observations = observationCount.value
    return Heard(reading(), observations)
}

/** What this monitor says now. */
internal fun NetworkMonitor.reading(): MonitorReading = MonitorReading(state.value, linkAddresses.value)

/** The key of the address [host], for a bind that names no port. */
internal suspend fun hostBindKey(host: String): PeerKey = IpAddress(host).peerKeyAt(0)
