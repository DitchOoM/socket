package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkState
import com.ditchoom.network.networkId
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.conn.HandshakeRule
import com.ditchoom.quic.quiche.core.conn.NetworkChange
import com.ditchoom.quic.quiche.core.path.MoveWanted
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.path.NextRung
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.SocketPin

// What the network feed asks of its connection for each step it judges: a move, a rehome, a rebind, or the way back.

/** The return schedule fell due: the default route the platform names is asked, from a second socket. */
internal suspend fun FeedTarget.returnAsked(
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

/**
 * The default route's fresh port, which a standby link's rung is followed by: a standby link refused or unanswered leaves
 * the silence to the default route at the ladder's next rung. With no route known the standby link is asked again.
 */
internal suspend fun defaultRung(
    now: Judged,
    bindKey: suspend (String) -> PathKey,
): NextRung =
    when (now.source) {
        is RouteSource.Unresolved -> NextRung.Same
        is RouteSource.Resolved, is RouteSource.PlatformAssigned -> {
            val host = towardOf(now.source, now.carried)
            val network = homeOf(host, now.reading.links, now.reading.state.networkId)
            NextRung.Then(MoveWanted(bindKey(host), priorOf(network), network))
        }
    }

/** A move off a socket pinned to the standby link is a way back: the standby carries, so the move is optional. */
private fun needOf(carried: Carried): Need =
    when (carried.pin) {
        is SocketPin.Default -> Need.Required
        is SocketPin.Network -> Need.Optional
    }

/** The address [carried] is bound to, on a port of its own. */
internal fun sameAddressAnyPort(carried: PathKey): PathKey = PathKey(carried.family, 0, carried.hi, carried.lo)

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
    bindKey: suspend (String) -> PathKey,
) {
    val named = now.reading.state.networkId
    val prior = RttPrior(HandshakeRule.priorOf(linkClassOf(named)))
    when (step) {
        HomeStep.Stay -> Unit
        HomeStep.Usable -> network(NetworkChange.Usable)
        HomeStep.Gone -> network(NetworkChange.Gone)
        HomeStep.Moved -> network(NetworkChange.Moved)
        HomeStep.Migrate -> towardRoute(now, bindKey) { bind, network -> migrate(bind, prior, network, named, needOf(now.carried)) }
        HomeStep.Claim -> rehome(now.carried.ticket, named)
        HomeStep.Rehome -> {
            rehome(now.carried.ticket, named)
            reopen(sameAddressAnyPort(now.carried.local), prior, named)
        }
        HomeStep.Rebind -> towardRoute(now, bindKey) { bind, network -> rebind(bind, prior, network, SocketPin.Default, NextRung.Same) }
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
