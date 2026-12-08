package com.ditchoom.socket.quic.core.edge

import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkObservation
import com.ditchoom.network.NetworkState
import com.ditchoom.socket.quic.core.time.LoopClock
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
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

/** Whether a pinned connection has been told its radio's network is gone. */
private enum class LossTold { No, Yes }

/**
 * Watches a pinned connection's radio on [context] while this scope runs: each state goes into [sight] (attached, or
 * offline once lost), and the first loss is told through [lost], once: the socket is on a network that is gone, and
 * nothing moves a pinned connection off it.
 */
internal fun CoroutineScope.watchRadio(
    pin: FirstPin.Radio,
    sight: NetworkSight,
    context: CoroutineContext = setupLane,
    lost: () -> Unit,
) {
    launch(context + CoroutineName("quic-core/pinned-radio")) {
        var told = LossTold.No
        pin.states.collect { now ->
            when (now) {
                RadioNow.Attached -> sight.saw(attachedOf(pin))
                RadioNow.Lost -> {
                    sight.saw(NetworkState.Offline)
                    if (told == LossTold.No) {
                        told = LossTold.Yes
                        lost()
                    }
                }
            }
        }
    }
}

/** The pinned radio's network, routable as attached. */
private fun attachedOf(pin: FirstPin.Radio): NetworkState = NetworkState.Routable(pin.pin.id, InternetAccess.Unobserved)

/** [state] as one more observation of a watched sight; an unobserved one sees nothing. */
private fun NetworkSight.saw(state: NetworkState) {
    when (this) {
        is NetworkSight.Unobserved -> Unit
        is NetworkSight.Watched -> observed(NetworkObservation.Unsequenced(state))
    }
}
