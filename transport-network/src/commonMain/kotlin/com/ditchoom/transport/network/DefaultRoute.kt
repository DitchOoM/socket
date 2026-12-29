package com.ditchoom.transport.network

import com.ditchoom.address.AroundVpn
import com.ditchoom.network.BlockReason
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.sansio.EngineApi
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.DefaultIs
import com.ditchoom.transport.beside

/**
 * The platform's default network, as far as it matters to a client that may want another one beside it. Whether it may is [beside]'s to say.
 */
@EngineApi
sealed interface DefaultRoute {
    /** A VPN: a socket put on a radio is outside its tunnel. */
    data object Tunnel : DefaultRoute

    /** A network of no known kind, which may be a VPN: treated as one. */
    data object Unnamed : DefaultRoute

    /** Known to be no VPN. */
    sealed interface Bare : DefaultRoute

    /** No network at all. */
    data object Offline : Bare

    /** A link the platform holds this app back on (Doze, a background restriction, Data Saver) or has suspended: it does so on every network. */
    data object HeldBack : Bare

    /** A link of a known kind. */
    data object Link : Bare
}

/** Whether a connection may use another network beside this default one. */
@EngineApi
fun AroundVpn.beside(route: DefaultRoute): BesideDefault = beside(route.toOthers())

/** What this default network is to a socket on another one. */
internal fun DefaultRoute.toOthers(): DefaultIs =
    when (this) {
        is DefaultRoute.Bare -> DefaultIs.NoVpn
        is DefaultRoute.Tunnel -> DefaultIs.Vpn
        is DefaultRoute.Unnamed -> DefaultIs.Untold
    }

/** What [state]'s network is to a client that may want another. */
@EngineApi
fun defaultRouteOf(state: NetworkState): DefaultRoute =
    when (state) {
        is NetworkState.Unknown -> DefaultRoute.Unnamed
        is NetworkState.Offline -> DefaultRoute.Offline
        is NetworkState.LinkLocal -> routeOver(state.id)
        is NetworkState.Routable ->
            when (val route = routeOver(state.id)) {
                is DefaultRoute.Bare -> if (state.internet == HELD_BACK) DefaultRoute.HeldBack else route
                is DefaultRoute.Tunnel, is DefaultRoute.Unnamed -> route
            }
    }

private val HELD_BACK = InternetAccess.Observed.Blocked(BlockReason.Suspended)

private fun routeOver(id: NetworkId): DefaultRoute =
    when (id) {
        is NetworkId.Unidentified -> DefaultRoute.Unnamed
        is NetworkId.KindOnly -> routeOver(id.kind)
        is NetworkId.Link -> routeOver(id.kind)
    }

private fun routeOver(kind: NetworkKind): DefaultRoute =
    when (kind) {
        is NetworkKind.Vpn -> DefaultRoute.Tunnel
        is NetworkKind.Wifi, is NetworkKind.Cellular, is NetworkKind.Ethernet -> DefaultRoute.Link
        is NetworkKind.Other -> DefaultRoute.Unnamed
    }
