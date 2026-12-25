package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.IpAddress
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.network.asLinkAddress
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.RouteProbeFailure
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.testing.pathKeyOf
import com.ditchoom.quic.quiche.core.udp.sameNetwork
import com.ditchoom.trace.FlightEvidence
import kotlinx.coroutines.flow.MutableStateFlow

// The walk's words: what a device's platform may say during and after a connect, in which orders, and what must come of each.

/** A network of the walk's device. */
internal enum class WalkNet { A, B, Vpn, Tunnel }

/** An address one of them gives the device. */
internal enum class WalkAddress { First, OfAAgain, OfB, OfTheVpn, OfTheTunnel }

/** Where a socket is: the network it was opened on and the address it left from. */
internal data class Spot(
    val net: WalkNet,
    val address: WalkAddress,
)

/**
 * What the platform says next. The same word twice is the platform's confirmation: its network is validated, a VPN's transports are filled
 * in under the handle it has, and the device is where it was.
 */
internal enum class Says(
    val spot: Spot?,
    val tells: Tells = Tells.Everything,
) {
    None(null),
    A(Spot(WalkNet.A, WalkAddress.First)),
    ANewAddress(Spot(WalkNet.A, WalkAddress.OfAAgain)),
    BSameAddress(Spot(WalkNet.B, WalkAddress.First)),
    BNewAddress(Spot(WalkNet.B, WalkAddress.OfB)),
    Vpn(Spot(WalkNet.Vpn, WalkAddress.OfTheVpn)),

    /** The links alone: B is up with the address A has, both hold it, and the route and the name are what they were. */
    LinksOfBSameAddress(Spot(WalkNet.B, WalkAddress.First), Tells.LinksOnly),

    /** The links alone: B is up with an address of its own. */
    LinksOfBNewAddress(Spot(WalkNet.B, WalkAddress.OfB), Tells.LinksOnly),

    /** The name and the route move to B and its address, the links not yet told. */
    NameOfB(Spot(WalkNet.B, WalkAddress.OfB), Tells.NameAndRoute),

    /** A VPN that leaves the peer out: it is named and its address is among the links, and the route is where it was. */
    SplitTunnel(Spot(WalkNet.Tunnel, WalkAddress.OfTheTunnel), Tells.Tunnel),
    ;

    /** Where the route to the peer leaves from once this is said, where it left from before. */
    fun routeAfter(was: Spot?): Spot? =
        when (tells) {
            Tells.Everything, Tells.NameAndRoute -> spot
            Tells.LinksOnly, Tells.Tunnel -> was
        }

    /** What the links say once this is said, [holds] being what they said before: no network, no address. */
    fun tellLinks(holds: MutableMap<WalkNet, WalkAddress>) {
        if (tells == Tells.NameAndRoute) return
        spot?.let { holds[it.net] = it.address } ?: holds.clear()
    }

    companion object {
        /** What the platform says in one breath: the name, the route and the links together. */
        val together: List<Says> = entries.filter { it.tells == Tells.Everything }
    }
}

/** What a [Says] tells of the device. */
internal enum class Tells {
    /** The name, the route and the links, all at once. */
    Everything,

    /** The links alone. */
    LinksOnly,

    /** The name and the route, the links as they were. */
    NameAndRoute,

    /** The name and the links of a VPN that leaves the peer out, the route as it was. */
    Tunnel,
}

/** When it is said, against the steps of a connect. */
internal enum class ConnectStep {
    /** The connect looked at the platform; its socket is not open. */
    BeforeTheSocket,

    /** The socket is open; the connect has not looked again. */
    AfterTheSocket,

    /** The connect looked again; its feed does not exist. */
    BeforeTheFeed,

    /** The feed exists and has not run. */
    BeforeTheFeedRuns,

    /** The first flight is on its way. */
    InTheHandshake,

    /** The client's handshake is complete and not confirmed. */
    Unconfirmed,

    /** Ten milliseconds after what was said before, the handshake confirmed: a move made for that is not made yet. */
    SoonAfter,

    /** A second after what was said before. */
    LongAfter,
}

internal data class SaidAt(
    val says: Says,
    val at: ConnectStep,
) {
    override fun toString() = "$says@$at"
}

/** Whether the walk's platform reports which addresses its links carry. */
internal enum class LinkReports { Reported, NotReported }

/** How the connect finds the platform: a network named, or none yet although there is one. */
internal enum class FirstName { Named, NotYetNamed }

/** Every order of [length] readings out of [says], each at any step no earlier than the one before. */
internal fun ordersOf(
    length: Int,
    says: List<Says> = Says.together,
): Sequence<List<SaidAt>> =
    if (length == 0) {
        sequenceOf(emptyList())
    } else {
        ordersOf(length - 1, says).flatMap { before ->
            val told = before.toldSoFar()
            ConnectStep.entries.asSequence().filter { before.isEmpty() || it mayFollow before.last().at }.flatMap { at ->
                says
                    .asSequence()
                    .filter { it.isNewsAfter(before) && it.isPossibleAfter(before) && told.isChangedBy(it, before) }
                    .filter { !it.mergesWith(before, at) }
                    .map { before + SaidAt(it, at) }
            }
        }
    }

private infix fun ConnectStep.mayFollow(last: ConnectStep): Boolean =
    this >= last || (last >= ConnectStep.SoonAfter && this >= ConnectStep.SoonAfter)

/** Being told twice that there is no network says nothing, nor does a network confirmed twice, nor do the same links. */
private fun Says.isNewsAfter(before: List<SaidAt>): Boolean =
    when (before.asReversed().takeWhile { it.says == this }.size) {
        0 -> true
        1 -> this != Says.None && tells != Tells.LinksOnly
        else -> false
    }

/**
 * Whether a reading of the wider alphabet comes in one breath with the one next to it: what is said before the feed looks, or while one step
 * of the connect runs, is heard once, as it ends, and two readings that end as the reading before them leave a route that moved with nothing
 * the monitor says to show it.
 */
private fun Says.mergesWith(
    before: List<SaidAt>,
    at: ConnectStep,
): Boolean {
    val last = before.lastOrNull() ?: return false
    return last.at == at && at < ConnectStep.SoonAfter && (tells != Tells.Everything || last.says.tells != Tells.Everything)
}

/** A network's links do not give it another address while the route to the peer leaves from the one it had. */
private fun Says.isPossibleAfter(before: List<SaidAt>): Boolean {
    if (tells != Tells.LinksOnly) return true
    val route = before.routes().last()
    val told = spot
    return route == null || told == null || route.net != told.net || route.address == told.address
}

/** What the monitor says at a moment: the network named, whether that was said twice, and which addresses the links hold. */
private data class MonitorSays(
    val name: WalkNet?,
    val confirmed: Boolean,
    val holds: Map<WalkNet, WalkAddress>,
) {
    /** What is said once [says] is, [before] having been said. */
    fun after(
        says: Says,
        before: List<SaidAt>,
    ): MonitorSays {
        val held = LinkedHashMap(holds).also { says.tellLinks(it) }
        val last = before.lastOrNull { it.says.tells != Tells.LinksOnly }?.says
        return if (says.tells == Tells.LinksOnly) MonitorSays(name, confirmed, held) else MonitorSays(says.spot?.net, says == last, held)
    }

    /**
     * Whether [says] changes what the monitor says. A route that moves with the name and the links as they were changes nothing it says: the
     * platform's word is the same, and what is asked of the route for it is the answer already given.
     */
    fun isChangedBy(
        says: Says,
        before: List<SaidAt>,
    ): Boolean = after(says, before) != this
}

private fun List<SaidAt>.toldSoFar(): MonitorSays {
    var now = MonitorSays(null, false, mapOf(WalkNet.A to WalkAddress.First))
    val said = ArrayList<SaidAt>()
    for (reading in this) {
        now = now.after(reading.says, said)
        said += reading
    }
    return now
}

/** Where the route left from before the first reading, then after each: the device starts on A. */
internal fun List<SaidAt>.routes(): List<Spot?> = runningFold(Says.A.spot) { was, said -> said.says.routeAfter(was) }

/** The device: which network it is on, what its platform says, and which addresses its networks gave it. */
internal class WalkedDevice(
    start: FirstName,
    private val links: LinkReports,
    /** The address the client's socket is bound to: a rig's is a loopback one, whatever its name here. */
    private val atTheSocket: WalkAddress,
) : NetworkMonitor {
    /** Where the route to the peer leaves from: the network and the address. */
    var spot: Spot? = Says.A.spot
        private set
    private var last = if (start == FirstName.Named) Says.A else Says.None
    private var confirmed = false
    private val holds = linkedMapOf(WalkNet.A to WalkAddress.First)
    override val state =
        MutableStateFlow(if (start == FirstName.Named) stateOf(Says.A, InternetAccess.Observed.Pending) else NetworkState.Unknown)
    override val observationCount = MutableStateFlow(0L)
    override val linkAddresses = MutableStateFlow(linksNow())

    fun says(next: Says) {
        observationCount.value++
        spot = next.routeAfter(spot)
        next.tellLinks(holds)
        linkAddresses.value = linksNow()
        if (next.tells == Tells.LinksOnly) return
        confirmed = next == last
        last = next
        state.value = stateOf(next, if (confirmed) InternetAccess.Observed.Confirmed else InternetAccess.Observed.Pending)
    }

    /** Everything that tells this device from another one, for what follows. */
    fun standing(): List<Any?> = listOf(spot, last, confirmed, holds.toMap(), state.value)

    /**
     * Where a socket bound to [bind] is: on the network named if that gave out the address, else on the last one that did. Null where no
     * network has it: the system refuses that bind.
     */
    fun spotOf(bind: PathKey): Spot? {
        val address = WalkAddress.entries.first { pathKeyOf(literal(it), bind.port) == bind }
        return spot?.takeIf { it.address == address } ?: holds.entries.lastOrNull { it.value == address }?.let { Spot(it.key, address) }
    }

    fun literal(address: WalkAddress): String =
        when (address) {
            atTheSocket -> LOCALHOST_ADDRESS
            WalkAddress.First -> "127.0.0.2"
            WalkAddress.OfAAgain -> "127.0.0.3"
            WalkAddress.OfB -> "127.0.0.4"
            WalkAddress.OfTheVpn -> "127.0.0.5"
            WalkAddress.OfTheTunnel -> "127.0.0.6"
        }

    fun route(): RouteSource =
        when (val now = spot) {
            null -> RouteSource.Unresolved(RouteProbeFailure.SourceAddressUnknown)
            else -> RouteSource.Resolved(literal(now.address))
        }

    /** A VPN's transports come with its confirmation, under one handle. */
    fun idOf(
        net: WalkNet,
        access: InternetAccess = InternetAccess.Observed.Pending,
    ): NetworkId =
        when (net) {
            WalkNet.A -> NetworkId.Link(NetworkKind.Wifi, 1L)
            WalkNet.B -> NetworkId.Link(NetworkKind.Cellular, 2L)
            WalkNet.Vpn -> NetworkId.Link(NetworkKind.Vpn(transportsOf(access)), 9L)
            WalkNet.Tunnel -> NetworkId.Link(NetworkKind.Vpn(transportsOf(access)), 10L)
        }

    private fun transportsOf(access: InternetAccess): Set<NetworkKind> =
        if (access == InternetAccess.Observed.Confirmed) setOf(NetworkKind.Wifi) else emptySet()

    private fun linksNow(): LinkAddresses =
        when (links) {
            LinkReports.NotReported -> LinkAddresses.NotReported
            LinkReports.Reported ->
                LinkAddresses.Reported(
                    holds.entries.associate { (net, address) -> idOf(net) to setOf(IpAddress(literal(address)).asLinkAddress()) },
                )
        }

    private fun stateOf(
        says: Says,
        access: InternetAccess,
    ): NetworkState = says.spot?.let { NetworkState.Routable(idOf(it.net, access), access) } ?: NetworkState.Offline

    override fun close() = Unit
}

/** A connect whose socket is open and whose feed is about to start: what the readings before then left. */
internal class Opened(
    val opensAt: Spot,
    val on: OpenedOn,
    val before: Heard,
    val device: WalkedDevice,
    /** What is said after that. */
    val later: List<SaidAt>,
    private val links: LinkReports,
    val reach: PeerReach = PeerReach.OverANetwork,
) {
    /** Two orders with one key are one connect from here on. */
    val key: List<Any?> =
        listOf(
            opensAt,
            reach,
            on.networkOrNone(),
            device.reading() == before.reading && device.observationCount.value == before.observations,
            device.standing(),
            links,
            later,
        )
}

/** What a connection came to by the time the last reading had been acted on, and then once only the network named last was left. */
internal data class Came(
    /** Second sockets opened, moves made and datagrams sent. */
    val sockets: Int,
    val moves: Int,
    val datagrams: Int,
    /** Where its socket is. */
    val on: Spot?,
    val then: Then,
    /** How often its feed asked where the route leaves from. */
    val questions: Int,
) {
    sealed interface Then {
        /** The rig has no path to ask over, or there is no network. */
        data object NotAsked : Then

        /** A request was sent. */
        data class Asked(
            val answered: Boolean,
            val on: Spot?,
            val moves: Int,
        ) : Then
    }
}

/** Runs orders of readings, each connect that differs from the ones before once. */
internal class NetworkOrders {
    internal val seen = HashMap<List<Any?>, Came>()
    val runs: Int get() = seen.size

    /** What [order] came to on [connection], or null where it asks for nothing: no network to open the socket on, or an address nobody hears of. */
    inline fun walk(
        order: List<SaidAt>,
        start: FirstName,
        links: LinkReports,
        reach: PeerReach,
        connection: (Opened) -> Came,
    ): Walked? {
        if (links == LinkReports.NotReported && (order.any { it.says.tells == Tells.LinksOnly } || order.readdressedUnsaid())) return null
        val opened = open(order, start, links, reach) ?: return null
        return Walked(order, start, links, opened, seen.getOrPut(opened.key) { connection(opened) })
    }
}

/** What a walk found. */
internal class WalkReport(
    val orders: Int,
    /** The orders whose outcome is a fault, the first [MOST_FAULTS] of them. */
    val faults: List<String>,
)

/** Every order of as many readings out of [says] as [lengths] says, on [connection], each outcome judged by [fault]. */
internal inline fun walkOrders(
    lengths: IntRange,
    connection: (Opened) -> Came,
    fault: (Walked) -> String? = { it.fault() },
    says: List<Says> = Says.together,
    reach: PeerReach = PeerReach.OverANetwork,
): WalkReport {
    // A fault names its order, which runs again alike: the recordings of every connect before it say nothing, and there are too many to keep.
    FlightEvidence.discard()
    val walk = NetworkOrders()
    val faults = ArrayList<String>()
    var orders = 0
    for (length in lengths) {
        for (order in ordersOf(length, says)) {
            for (start in FirstName.entries) {
                for (links in LinkReports.entries) {
                    val walked = walk.walk(order, start, links, reach, connection) ?: continue
                    orders++
                    fault(walked)?.let { faults += "$walked: $it" }
                    if (faults.size == MOST_FAULTS) return WalkReport(orders, faults)
                }
            }
        }
    }
    return WalkReport(orders, faults)
}

internal const val MOST_FAULTS = 20

/** The connect as its lane runs it, up to the feed: it looks, opens, looks again. */
internal fun open(
    order: List<SaidAt>,
    start: FirstName,
    links: LinkReports,
    reach: PeerReach = PeerReach.OverANetwork,
): Opened? {
    val opensAt = order.routes()[order.count { it.at == ConnectStep.BeforeTheSocket }] ?: return null
    val device = WalkedDevice(start, links, opensAt.address)

    fun tell(at: ConnectStep) = order.filter { it.at == at }.forEach { device.says(it.says) }
    val before = device.heardSoFar()
    tell(ConnectStep.BeforeTheSocket)
    tell(ConnectStep.AfterTheSocket)
    val on = openedOn(reach, FirstPin.Default, before, device.heardSoFar(), pathKeyOf(LOCALHOST_ADDRESS, 0))
    tell(ConnectStep.BeforeTheFeed)
    tell(ConnectStep.BeforeTheFeedRuns)
    return Opened(opensAt, on, before, device, order.filter { it.at > ConnectStep.BeforeTheFeedRuns }, links, reach)
}

/**
 * Whether the device's address changes on the network it is on with nobody hearing of it: a platform that reports no addresses says nothing of
 * that. What is said in one moment is heard once, as it is in the end, and whatever was said while the socket was opened has the route
 * looked at once the feed runs.
 */
internal fun List<SaidAt>.readdressedUnsaid(): Boolean {
    val heard = ArrayList<Spot?>()
    if (none { it.at <= ConnectStep.BeforeTheFeedRuns }) heard += Says.A.spot
    val routes = routes()
    forEachIndexed { n, said ->
        val next = getOrNull(n + 1)
        val overheard =
            next != null && (next.at <= ConnectStep.BeforeTheFeedRuns || (next.at == said.at && said.at < ConnectStep.SoonAfter))
        if (!overheard) heard += routes[n + 1]
    }
    return heard.zipWithNext { was, now -> was != now && was != null && was.net == now?.net }.any { it }
}

/** An order and what came of it. */
internal class Walked(
    val order: List<SaidAt>,
    private val start: FirstName,
    private val links: LinkReports,
    private val opened: Opened,
    val came: Came,
) {
    /** Where the route to the peer leaves from after each reading, the first being where the device was. */
    private val routes: List<Spot?> = order.routes()

    /** Where the route left from in the end; none if the platform said last that there is no network. */
    private val named: Spot? = routes.last()

    /**
     * How often the socket had to follow the device. A client may not move before its handshake is confirmed, so where the device was before
     * then does not count, only where it was in the end.
     */
    private val changes: Int
        get() {
            val early = order.count { it.at <= ConnectStep.Unconfirmed }
            val confirmedAt = routes.take(early + 1).lastOrNull { it != null } ?: Says.A.spot
            val places = listOf(opened.opensAt, confirmedAt) + routes.drop(early + 1).filterNotNull()
            return places.zipWithNext().count { (was, now) -> was != now }
        }

    /**
     * What a split tunnel costs, the known limits documented at [feedNetwork]. A VPN that leaves the peer out is a name that changed with the
     * route where it was. Where the links do not say who holds the route's address (a platform that reports no addresses holds none), the
     * connection reopens the socket on the network named, and again when the name changes back: a move for each. And where a move toward the
     * route's new address is still under way, a name that changes is another want (a want under another name is a want of its own, and the
     * move is asked again under it): a socket for each.
     */
    private val unseen: Int
        get() {
            val holds = linkedMapOf(WalkNet.A to WalkAddress.First)
            var name: WalkNet? = Says.A.spot?.net
            var count = 0
            var displaced = false
            var underWay = false
            var lastRoute: Spot? = Says.A.spot
            order.forEachIndexed { n, said ->
                said.says.tellLinks(holds)
                if (said.at == ConnectStep.LongAfter) underWay = false
                val named =
                    when (said.says.tells) {
                        Tells.LinksOnly -> name
                        Tells.Everything, Tells.NameAndRoute, Tells.Tunnel -> said.says.spot?.net
                    }
                val route = routes[n + 1]
                val renamed = name != null && named != null && named != name
                if (route != null) {
                    if (route != lastRoute) {
                        displaced = false
                        underWay = true
                    } else if (renamed) {
                        val held = links == LinkReports.Reported && route.address in holds.values
                        // The socket is reopened for the name, and again when the name changes back.
                        if (!held) {
                            count++
                            displaced = true
                        } else if (displaced) {
                            count++
                            displaced = false
                        }
                        if (underWay) count++
                    }
                    lastRoute = route
                }
                if (named != null) name = named
            }
            return count
        }

    /**
     * The connect could not know its socket's network: it was not named for sure, or a VPN that leaves the peer out took the name, and another
     * network gives out the same address. The connection then finds it on the network named, and only the silence of its path can say
     * otherwise (the known limit documented at [feedNetwork]).
     */
    val unknowable: Boolean =
        (!(opened.on.networkOrNone().sameNetwork(opened.device.idOf(opened.opensAt.net))) || order.any { it.says.tells == Tells.Tunnel }) &&
            (listOf(Says.A.spot) + order.map { it.says.spot }).any { it?.address == opened.opensAt.address && it.net != opened.opensAt.net }

    /** What a connection to this host does for anything its platform says: nothing. */
    fun faultOnThisHost(): String? =
        if (came.sockets + came.moves + came.questions == 0) null else "${came.questions} questions for a peer that is this host"

    fun fault(): String? {
        // Taken for a network it is not on, the socket costs one move to find that out.
        val moves = (if (unknowable) changes + 1 else changes) + unseen
        if (came.sockets > moves) return "${came.sockets} sockets for $changes changes"
        if (came.moves > moves) return "${came.moves} moves for $changes changes"
        if (named == null) return null
        if (came.on != named && !unknowable) return "on ${came.on}, $named was named last"
        return when (val then = came.then) {
            is Came.Then.NotAsked -> null
            is Came.Then.Asked ->
                when {
                    !then.answered -> "a request was not answered on ${then.on}"
                    then.on != named -> "a request left it on ${then.on}, $named was named last"
                    then.moves > moves -> "${then.moves} moves in all for $changes changes"
                    else -> null
                }
        }
    }

    override fun toString() = "$start $links $order (${came.sockets} sockets, ${came.moves} moves, ${came.datagrams} datagrams)"
}
