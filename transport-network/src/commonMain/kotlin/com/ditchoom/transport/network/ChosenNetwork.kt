@file:OptIn(InternalAddressApi::class)

package com.ditchoom.transport.network

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dialed
import com.ditchoom.address.InternalAddressApi
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.networkId
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.DeviceNetworks
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.NetworkEnd
import com.ditchoom.transport.NetworkHere
import com.ditchoom.transport.NetworkHold
import com.ditchoom.transport.NetworkLookup
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.NetworkStands
import com.ditchoom.transport.NetworkTaken
import com.ditchoom.transport.RouteAnswer
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.wayOver
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart

/** The networks the device's monitor tells of ([networkMonitor]), judged by [AllowedRoutes]: what `withNetworks` puts in a config. */
internal data object ThisDevicesNetworks : DeviceNetworks {
    override suspend fun take(
        config: TransportConfig,
        dialed: Dialed,
        around: AroundVpn,
    ): NetworkTaken = AllowedRoutes(config.networks, around, dialed, config.networkMonitor()).taken(standbySourceOfThisDevice, ::lookupOn)
}

/** How a name is looked up on the network [pin] names, where this platform can. */
internal expect fun lookupOn(pin: NetworkPin): NetworkLookup

/**
 * The network a connection that cannot move is put on: the platform's default one if it is allowed, else another the device is on, else mobile,
 * which the system is asked for. Mobile is asked for, and held for as long as the connection lives, also where it is the default one while Wi-Fi is not
 * allowed: the system gives it up as soon as there is Wi-Fi.
 */
internal suspend fun AllowedRoutes.taken(
    source: StandbySource,
    lookup: (NetworkPin) -> NetworkLookup,
): NetworkTaken {
    heard()
    val state = whole.state.value
    val here =
        when (val system = system()) {
            is RouteAnswer.By -> system
            is RouteAnswer.Refused -> if (state is NetworkState.Up) beside(state, system.failure.why) else system
        }
    if (source is StandbySource.Claimable) {
        when (val radio = first(setOf(NetworkKind.Cellular))) {
            FirstRoute.System -> Unit
            is FirstRoute.Of -> {
                val onMobile = state.networkId.let { it is NetworkId.Link && it.kind == NetworkKind.Cellular }
                val beside = besideDefault(state)
                if ((here is RouteAnswer.Refused || onMobile) && beside is BesideDefault.May) return mobile(source, beside, lookup)
            }
            // Says more than the default network's own refusal does: a VPN may be what keeps mobile from being asked for.
            is FirstRoute.None -> if (here is RouteAnswer.Refused) return NetworkTaken.Refused(radio.failure.why)
        }
    }
    return when (here) {
        is RouteAnswer.Refused -> NetworkTaken.Refused(here.failure.why)
        is RouteAnswer.By ->
            when (val route = here.route) {
                DialRoute.OfTheSystem -> NetworkTaken.OfTheSystem
                is DialRoute.Over ->
                    NetworkTaken.On(
                        MonitoredHold(this, route, idOf(route.network.pin, state), Asked.Nothing, lookup(route.network.pin)),
                    )
            }
    }
}

private suspend fun AllowedRoutes.mobile(
    source: StandbySource.Claimable,
    beside: BesideDefault.May,
    lookup: (NetworkPin) -> NetworkLookup,
): NetworkTaken {
    if (source is StandbySource.Holdable &&
        source.standing() == StandbyGrant.NotHeld
    ) {
        return NetworkTaken.Refused(NetworkRefusal.NotPermitted)
    }
    val hold = source.claim(beside, NetworkKind.Cellular)
    var handedOn = false
    try {
        val now = hold.changes.onStart { emit(hold.now()) }.first { it is StandbyNow.Attached } as StandbyNow.Attached
        // Asked again: a VPN may have come up while the radio did.
        val state = whole.state.value
        return when (val still = besideDefault(state)) {
            is BesideDefault.No -> NetworkTaken.Refused(still.why)
            is BesideDefault.May -> {
                val route = wayOver(NetworkHere(traits(now.network), now.pin, defaultRouteOf(state).toOthers()), still)
                handedOn = true
                NetworkTaken.On(MonitoredHold(this, route, now.network, Asked.For(hold), lookup(now.pin)))
            }
        }
    } finally {
        if (!handedOn) hold.release()
    }
}

/** What was asked of the system for a network. */
private sealed interface Asked {
    /** The device was on it already. */
    data object Nothing : Asked

    class For(
        val hold: StandbyHold<*>,
    ) : Asked
}

/** A network as long as the device's monitor tells of it, and no VPN comes up that the connection may not go around. */
private class MonitoredHold(
    private val routes: AllowedRoutes,
    override val route: DialRoute.Over,
    private val id: NetworkId,
    private val asked: Asked,
    override val lookup: NetworkLookup,
) : NetworkHold {
    /** A network that no monitor had told of when it was taken is not missed later. */
    private val wasTold = routes.has(id)

    override fun now(): NetworkStands {
        val state = routes.whole.state.value
        return when {
            // A monitor that says nothing for a moment is no VPN: an end cannot be taken back.
            state is NetworkState.Up && routes.sendsAt(state, route.network.pin) == Sends.Held -> NetworkStands.Ended(NetworkEnd.BesideVpn)
            wasTold && !routes.has(id) -> NetworkStands.Ended(NetworkEnd.Gone)
            asked is Asked.For && asked.hold.now() is StandbyNow.Unattached -> NetworkStands.Ended(NetworkEnd.Gone)
            else -> NetworkStands.Yet
        }
    }

    override suspend fun ended(): NetworkEnd {
        val radio: Flow<*> = if (asked is Asked.For) asked.hold.changes else emptyFlow<Unit>()
        val news = with(routes.whole) { merge(state, linkAddresses, observations, radio) }
        return (news.map { afterReading() }.first { it is NetworkStands.Ended } as NetworkStands.Ended).why
    }

    private suspend fun afterReading(): NetworkStands {
        routes.readCards()
        return now()
    }

    override fun release() {
        if (asked is Asked.For) asked.hold.release()
    }
}
