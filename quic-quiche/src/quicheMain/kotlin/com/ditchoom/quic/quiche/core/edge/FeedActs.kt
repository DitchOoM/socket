package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AroundVpn
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkState
import com.ditchoom.network.networkId
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.conn.HandshakeRule
import com.ditchoom.quic.quiche.core.loop.Telling
import com.ditchoom.quic.quiche.core.path.MoveWanted
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.path.NextRung
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.hostLiteral
import com.ditchoom.quic.quiche.withPort
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.network.DefaultRoute
import com.ditchoom.transport.network.beside
import com.ditchoom.transport.network.defaultRouteOf

// What the network feed asks of its connection for each step it judges: a move, a rehome, a rebind, or the way back.

/** The platform's network is [state]: a path that does not answer is probed, for what the platform said of it or at the time that was put off to. */
internal fun FeedTarget.probed(state: NetworkState) {
    if (state is NetworkState.Up) network(NetworkChange.News)
}

/** The return schedule fell due: the default route the platform names is asked, from a second socket. */
internal suspend fun FeedTarget.returnAsked(
    judged: MonitorReading,
    routeSource: suspend () -> RouteSource,
    bindKey: suspend (String) -> PeerKey,
) {
    if (judged.state !is NetworkState.Up) return
    val now = Judged(judged, routeSource(), carried.read())
    when (now.source) {
        is RouteSource.Resolved -> act(HomeStep.Migrate, now, bindKey)
        is RouteSource.PlatformAssigned, is RouteSource.Unresolved -> Unit
    }
}

/**
 * The default route's fresh port, which a standby link's rung is followed by: a standby link refused or unanswered leaves
 * the silence to the default route at the ladder's next rung. With no route known the standby link is asked again.
 */
internal suspend fun defaultRung(
    now: Judged,
    bindKey: suspend (String) -> PeerKey,
): NextRung =
    when (now.source) {
        is RouteSource.Unresolved -> NextRung.Same
        is RouteSource.Resolved, is RouteSource.PlatformAssigned -> {
            val host = towardOf(now.source, now.carried)
            val network = homeOf(host, now.reading.links, now.reading.state.networkId)
            NextRung.Then(MoveWanted(bindKey(host), priorOf(network), network))
        }
    }

/**
 * A move off a socket pinned to the standby link is a way back: the standby carries, so the move is made only to a path
 * that answers in time. Onto a VPN, or a network that may be one, which the connection may not go [around], it is made however slow
 * that is: what the connection sends belongs there.
 */
private fun needOf(
    carried: Carried,
    route: DefaultRoute,
    around: AroundVpn,
): Need =
    when (carried.pin) {
        is SocketPin.Default -> Need.Required
        is SocketPin.Network ->
            when (around.beside(route)) {
                is BesideDefault.No -> Need.Optional
                is BesideDefault.May -> Need.Prompt
            }
    }

/** The address [carried] is bound to, on a port of its own. */
internal fun sameAddressAnyPort(carried: PeerKey): PeerKey = carried.withPort(0)

internal fun priorOf(network: NetworkId): RttPrior = RttPrior(HandshakeRule.priorOf(linkClassOf(network)))

/** One reading of the monitor, the route to the peer asked for it, and the socket that carried as it was read. */
internal class Judged(
    val reading: MonitorReading,
    val source: RouteSource,
    val carried: Carried,
)

/**
 * What [step] asks of the connection: a move toward the address [now]'s route leaves from, on the network that carries
 * it; a rehome of the socket that carried as [now] was read, on the network [now] names.
 */
internal suspend fun FeedTarget.act(
    step: HomeStep,
    now: Judged,
    bindKey: suspend (String) -> PeerKey,
) {
    val named = now.reading.state.networkId
    val prior = RttPrior(HandshakeRule.priorOf(linkClassOf(named)))
    when (step) {
        HomeStep.Stay -> Unit
        HomeStep.Usable -> network(NetworkChange.Usable)
        HomeStep.Gone -> network(NetworkChange.Gone)
        HomeStep.Moved -> network(NetworkChange.Moved)
        HomeStep.Migrate ->
            towardRoute(
                now,
                bindKey,
            ) { bind, network -> migrate(bind, prior, network, named, needOf(now.carried, defaultRouteOf(now.reading.state), around)) }
        HomeStep.Claim -> rehome(now.carried.ticket, named, Telling.Connection)
        HomeStep.Name -> rehome(now.carried.ticket, named, Telling.LoopOnly)
        HomeStep.Rehome -> {
            val on = holderOf(now.carried.local.hostLiteral(), now.reading.links, named)
            rehome(now.carried.ticket, on, Telling.Connection)
            reopen(sameAddressAnyPort(now.carried.local), priorOf(on), on)
        }
        HomeStep.Rebind -> towardRoute(now, bindKey) { bind, network -> rebind(bind, prior, network, SocketPin.Default, NextRung.Same) }
    }
}

/** The route is back on the socket [now] says carries: what was asked for elsewhere is given up. */
internal fun FeedTarget.stays(now: Judged) {
    val named = now.reading.state.networkId
    stays(now.carried.ticket, sameAddressAnyPort(now.carried.local), priorOf(named), now.carried.network, named)
}

/** Asks [ask] for a socket on the address [now]'s route leaves from, on the link the monitor says carries it. */
private suspend inline fun towardRoute(
    now: Judged,
    bindKey: suspend (String) -> PeerKey,
    ask: (PeerKey, NetworkId) -> Unit,
) {
    val host = towardOf(now.source, now.carried)
    ask(bindKey(host), homeOf(host, now.reading.links, now.reading.state.networkId))
}
