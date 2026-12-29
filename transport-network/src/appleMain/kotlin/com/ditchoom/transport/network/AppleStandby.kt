package com.ditchoom.transport.network

import com.ditchoom.address.InterfaceKind
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkUse
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.NetworkPin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import platform.Network.nw_interface_get_index
import platform.Network.nw_interface_type_cellular
import platform.Network.nw_interface_type_wifi
import platform.Network.nw_path_enumerate_interfaces
import platform.Network.nw_path_get_status
import platform.Network.nw_path_is_constrained
import platform.Network.nw_path_monitor_cancel
import platform.Network.nw_path_monitor_create_with_type
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_status_satisfiable
import platform.Network.nw_path_status_satisfied
import platform.Network.nw_path_status_t
import platform.darwin.dispatch_queue_create

/**
 * Network.framework lets a socket require the interface type of either radio, and nothing keeps one attached:
 * a claim asks the system for nothing. It is a path monitor for that interface type, which says whether a socket could use it now and
 * whether its network is in Low Data Mode; only the socket pinned to it afterwards uses the radio. So an app that iOS suspends holds
 * nothing meanwhile but that socket, which iOS takes from it, and a claim's time runs on ([SleeplessClock]).
 *
 * Whether cellular is roaming is said by no API: `NWPath` knows expensive and constrained, `CTCarrier` is deprecated without a
 * replacement and never said it. A user who switched data roaming off has no path there, which the monitor says.
 */
internal object AppleStandby : StandbySource.Claimable {
    override val pace = StandbyPace()

    override fun useAhead(radio: NetworkKind.Radio): RadioTerms = termsOf(radio, LowDataMode.Off)

    override fun <R : NetworkKind.Radio> claim(
        beside: BesideDefault.May,
        radio: R,
    ): StandbyHold<R> = PathHold(radio)
}

/** A claim on [radio]'s network: the system's word on a path over that interface type, until it is released. */
private class PathHold<R : NetworkKind.Radio>(
    radio: R,
) : StandbyHold<R> {
    private val state = MutableStateFlow<StandbyNow>(StandbyNow.Unattached)
    private val monitor = nw_path_monitor_create_with_type(interfaceTypeOf(radio))

    init {
        // Serial: each update is judged by the one before it.
        nw_path_monitor_set_queue(monitor, dispatch_queue_create("com.ditchoom.network.standby", null))
        nw_path_monitor_set_update_handler(monitor) { path ->
            var index = 0u
            nw_path_enumerate_interfaces(path) { first ->
                index = nw_interface_get_index(first)
                false
            }
            val lowData = if (nw_path_is_constrained(path)) LowDataMode.On else LowDataMode.Off
            state.value = state.value.then(radio, nw_path_get_status(path), index, lowData)
        }
        nw_path_monitor_start(monitor)
    }

    override fun now(): StandbyNow = state.value

    override val changes: Flow<StandbyNow> = state

    override fun release() = nw_path_monitor_cancel(monitor)
}

/** Whether the user has a network in Low Data Mode. */
internal enum class LowDataMode { Off, On }

/**
 * What a claim on [radio] attaches once the system says [status] of its path, over the interface [index] (0 for none yet). A path that
 * a connection would bring up (`satisfiable`) is one to try. A network keeps the name it attached under, as a move under way toward it is
 * recognised by it.
 */
internal fun StandbyNow.then(
    radio: NetworkKind.Radio,
    status: nw_path_status_t,
    index: UInt,
    lowData: LowDataMode,
): StandbyNow {
    if (status != nw_path_status_satisfied && status != nw_path_status_satisfiable) return StandbyNow.Unattached
    val terms = termsOf(radio, lowData)
    return when (this) {
        is StandbyNow.Attached -> StandbyNow.Attached(network, pin, terms)
        is StandbyNow.Unattached -> {
            val id = if (index == 0u) NetworkId.KindOnly(radio) else NetworkId.Link(radio, index.toLong())
            StandbyNow.Attached(id, NetworkPin.Kind(interfaceKindOf(radio)), terms)
        }
    }
}

/** Low Data Mode is the user's word to leave a network alone wherever that can wait, and the default one is there. */
private fun termsOf(
    radio: NetworkKind.Radio,
    lowData: LowDataMode,
): RadioTerms =
    when (lowData) {
        LowDataMode.On -> RadioTerms.Said(NetworkUse.Forbidden)
        LowDataMode.Off ->
            when (radio) {
                is NetworkKind.Wifi -> RadioTerms.Said(NetworkUse.Home)
                is NetworkKind.Cellular -> RadioTerms.RoamingUnsaid
            }
    }

private fun interfaceTypeOf(radio: NetworkKind.Radio) =
    when (radio) {
        is NetworkKind.Wifi -> nw_interface_type_wifi
        is NetworkKind.Cellular -> nw_interface_type_cellular
    }

/** What a socket is asked to require: the type, not the interface of the moment, as a radio gets another one with its next network. */
private fun interfaceKindOf(radio: NetworkKind.Radio): InterfaceKind =
    when (radio) {
        is NetworkKind.Wifi -> InterfaceKind.Wifi
        is NetworkKind.Cellular -> InterfaceKind.Cellular
    }
