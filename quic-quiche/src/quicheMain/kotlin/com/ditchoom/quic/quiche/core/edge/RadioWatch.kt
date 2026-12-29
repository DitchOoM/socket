package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkObservation
import com.ditchoom.network.NetworkState
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.transport.network.AllowedRoutes
import com.ditchoom.transport.network.Sends
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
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
        is FirstPin.Radio -> NetworkSight.Watched(NetworkObservation.Unsequenced(attachedOf(pin)), clock)
    }

/** Whether a pinned connection has been told its radio's network is gone, and not told since that it is back. */
private enum class LossTold { No, Yes }

/**
 * Watches a pinned connection's radio on [context] while this scope runs. A radio that the connection may not use now, as a VPN came up that
 * it may not go around, counts as lost ([routes]): nothing is sent on it then. Each state goes into [sight] (attached, or
 * offline once lost), and each change of it is told through [tell] once: [NetworkChange.PinnedLost] when the platform
 * reports the network gone, [NetworkChange.Usable] when it reports it attached again. Both are hints: the pinned socket
 * stays on its network whatever is told, nothing moves it, and the connection ends only by its own ends.
 */
internal fun CoroutineScope.watchRadio(
    pin: FirstPin.Radio,
    routes: AllowedRoutes,
    sight: NetworkSight,
    context: CoroutineContext = setupLane,
    tell: (NetworkChange) -> Unit,
) {
    launch(context + CoroutineName("quic-core/pinned-radio")) {
        var told = LossTold.No
        combine(pin.states, routes.sendsOver(pin.pin.pin), ::asUsable).collect { now ->
            when (now) {
                RadioNow.Attached -> {
                    sight.saw(attachedOf(pin))
                    if (told == LossTold.Yes) {
                        told = LossTold.No
                        tell(NetworkChange.Usable)
                    }
                }
                RadioNow.Lost -> {
                    sight.saw(NetworkState.Offline)
                    if (told == LossTold.No) {
                        told = LossTold.Yes
                        tell(NetworkChange.PinnedLost)
                    }
                }
            }
        }
    }
}

/** [radio] as the connection has it: one it may not send on is lost to it. */
private fun asUsable(
    radio: RadioNow,
    sends: Sends,
): RadioNow = if (sends == Sends.Go) radio else RadioNow.Lost

/** The pinned radio's network, routable as attached. */
private fun attachedOf(pin: FirstPin.Radio): NetworkState = NetworkState.Routable(pin.pin.id, InternetAccess.Unobserved)

/** [state] as one more observation of a watched sight; an unobserved one sees nothing. */
private fun NetworkSight.saw(state: NetworkState) {
    when (this) {
        is NetworkSight.Unobserved -> Unit
        is NetworkSight.Watched -> observed(NetworkObservation.Unsequenced(state))
    }
}
