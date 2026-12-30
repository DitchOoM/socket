package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkObservation
import com.ditchoom.network.NetworkState
import com.ditchoom.quic.quiche.anyOfItsFamily
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.path.NextRung
import com.ditchoom.quic.quiche.core.path.PathNews
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.transport.ConnectionNetwork
import com.ditchoom.transport.NetworkStands
import com.ditchoom.transport.network.AllowedRoutes
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/**
 * What a client whose first socket opened as [pin] says sees: the default network on [monitor], or, pinned, its radio's
 * network, attached as the connect found it.
 */
internal fun sightOf(
    pin: FirstPin,
    monitor: NetworkMonitor,
    clock: LoopClock,
): NetworkSight =
    when (pin) {
        is FirstPin.Default -> sightOf(monitor, clock)
        is FirstPin.Radio -> NetworkSight.Watched(NetworkObservation.Unsequenced(attached(pin.pin)), clock)
    }

/** Whether a pinned connection has been told its radio's network is gone, and not told since that it is back. */
private enum class LossTold { No, Yes }

/**
 * What a pinned connection hears while this scope runs: what becomes of its radio's network ([watchRadio]), told through [tell], and, where
 * it moves on its own, a fresh socket there for each silence of its path ([feedRadio]).
 */
internal fun CoroutineScope.followRadio(
    pin: FirstPin.Radio,
    routes: AllowedRoutes,
    sight: NetworkSight,
    onMove: OnMove,
    target: FeedTarget,
    context: CoroutineContext = setupLane,
    stands: (ConnectionNetwork, NetworkStands) -> Unit,
    tell: (NetworkChange) -> Unit,
) {
    watchRadio(pin, routes, sight, context, stands, tell)
    when (onMove) {
        OnMove.Migrate -> feedRadio(pin, target, context)
        OnMove.Stay -> Unit
    }
}

/**
 * Watches a pinned connection's radio on [context] while this scope runs. A VPN that comes up, as [routes] tell it, takes the radio from
 * nobody: the connection goes on there, and [stands] hears of it. Each state goes into [sight] (attached, or
 * offline once lost), and each change of it is told through [tell] once: [NetworkChange.PinnedLost] when the platform
 * reports the network gone or replaced by another, [NetworkChange.Usable] when it reports it attached again. Both are hints: the pinned socket
 * stays on its network whatever is told, and the connection ends only by its own ends. A socket on the radio's next network is [feedRadio]'s.
 */
internal fun CoroutineScope.watchRadio(
    pin: FirstPin.Radio,
    routes: AllowedRoutes,
    sight: NetworkSight,
    context: CoroutineContext = setupLane,
    stands: (ConnectionNetwork, NetworkStands) -> Unit,
    tell: (NetworkChange) -> Unit,
) {
    launch(context + CoroutineName("quic-core/pinned-radio-vpn")) {
        routes.standing(pin.pin.pin).collect { stands(routes.named(pin.pin.id), it) }
    }
    launch(context + CoroutineName("quic-core/pinned-radio")) {
        var told = LossTold.No
        pin.states.collect { now ->
            val has =
                when (now) {
                    is RadioNow.Attached -> {
                        sight.saw(attached(now.pin))
                        now.pin.id == pin.pin.id
                    }
                    is RadioNow.Lost -> {
                        sight.saw(NetworkState.Offline)
                        false
                    }
                }
            when (told) {
                LossTold.Yes ->
                    if (has) {
                        told = LossTold.No
                        tell(NetworkChange.Usable)
                    }
                LossTold.No ->
                    if (!has) {
                        told = LossTold.Yes
                        tell(NetworkChange.PinnedLost)
                    }
            }
        }
    }
}

/**
 * The feed of a pinned connection that moves on its own: its radio is the only network it hears of. Each silence of its path asks for a fresh
 * port on the network the radio has, which may be another one than the socket is on; while the radio has none, the ask waits for one. The
 * default route is never asked for, nor another radio, whatever they do.
 */
private fun CoroutineScope.feedRadio(
    pin: FirstPin.Radio,
    target: FeedTarget,
    context: CoroutineContext,
): Job =
    launch(context + CoroutineName("quic-core/pinned-radio-path")) {
        var radio: RadioNow = RadioNow.Attached(pin.pin)
        // Silences are counted from 1. What the last ask was for: the same silence is served once on each network.
        var served = 0L
        var servedOn: NetworkId = NetworkId.Unidentified
        val silences =
            flow {
                while (true) {
                    emit(
                        target.news.wake.pending
                            .receive(),
                    )
                }
            }
        merge(pin.states.map { radio = it }, silences).collect {
            val on =
                when (val now = radio) {
                    is RadioNow.Attached -> now.pin
                    is RadioNow.Lost -> return@collect
                }
            val look = target.look()
            if (look.told.news !is PathNews.Silent || (look.told.silences == served && on.id == servedOn)) return@collect
            served = look.told.silences
            servedOn = on.id
            val local = look.carried.local
            val bind = if (on.id == look.carried.network) sameAddressAnyPort(local) else local.anyOfItsFamily()
            target.rebind(bind, priorOf(on.id), on.id, on, NextRung.Same)
        }
    }

/** [pin]'s network, routable as attached. */
private fun attached(pin: SocketPin.Network): NetworkState = NetworkState.Routable(pin.id, InternetAccess.Unobserved)

/** [state] as one more observation of a watched sight; an unobserved one sees nothing. */
private fun NetworkSight.saw(state: NetworkState) {
    when (this) {
        is NetworkSight.Unobserved -> Unit
        is NetworkSight.Watched -> observed(NetworkObservation.Unsequenced(state))
    }
}
