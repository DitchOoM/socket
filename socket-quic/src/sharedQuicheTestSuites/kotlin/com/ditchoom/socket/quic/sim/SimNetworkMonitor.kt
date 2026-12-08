package com.ditchoom.socket.quic.sim

import com.ditchoom.socket.InternetAccess
import com.ditchoom.socket.LinkAddresses
import com.ditchoom.socket.MonitorCapability
import com.ditchoom.socket.MonitorMechanism
import com.ditchoom.socket.NetworkMonitor
import com.ditchoom.socket.NetworkState
import com.ditchoom.socket.NumericAddress
import com.ditchoom.socket.ParsedAddress
import com.ditchoom.socket.ReachResolution
import com.ditchoom.socket.transport.NetworkId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A [NetworkMonitor] a test sets by hand: the state and the link addresses are whatever the test last published. */
internal class SimNetworkMonitor(
    initial: NetworkState = NetworkState.Routable(NetworkId.Unidentified, InternetAccess.Unobserved),
    override val capability: MonitorCapability =
        MonitorCapability(MonitorMechanism.PlatformSignalled, ReachResolution.RouteAndInternet),
) : NetworkMonitor {
    private val _state = MutableStateFlow(initial)
    override val state: StateFlow<NetworkState> = _state.asStateFlow()

    private val _linkAddresses = MutableStateFlow<LinkAddresses>(LinkAddresses.NotReported)
    override val linkAddresses: StateFlow<LinkAddresses> = _linkAddresses.asStateFlow()

    /**
     * Report which addresses each link carries, by numeric literal. Script it before the state that
     * names a link, as a platform monitor publishes it.
     */
    fun setLinkAddresses(byLink: Map<NetworkId, List<String>>) {
        _linkAddresses.value =
            LinkAddresses.Reported(
                byLink.mapValues { (_, literals) ->
                    literals.mapTo(LinkedHashSet()) { (NumericAddress.parse(it) as ParsedAddress.Address).address }
                },
            )
    }

    /** Publish an arbitrary state. */
    fun set(value: NetworkState) {
        _state.value = value
    }

    /**
     * Swap identity, keeping the current rung — "the platform handed us a different link", which is
     * exactly the auto-migration trigger. From a rung with no link, a link appearing is
     * `Routable(id, Unobserved)`.
     */
    fun setNetworkId(value: NetworkId) {
        _state.value =
            when (val current = _state.value) {
                is NetworkState.LinkLocal -> NetworkState.LinkLocal(value)
                is NetworkState.Routable -> current.copy(id = value)
                NetworkState.Offline, NetworkState.Unknown ->
                    NetworkState.Routable(value, InternetAccess.Unobserved)
            }
    }

    override fun close() {}

    companion object {
        /**
         * A monitor already routable on [id] — the common "connected on this link" start.
         *
         * A named factory rather than a second constructor parameter beside `initial`: two parameters
         * that both describe the starting value can disagree, and a caller passing both would have had
         * one silently ignored. One value in, no impossible combination.
         */
        fun on(id: NetworkId): SimNetworkMonitor = SimNetworkMonitor(NetworkState.Routable(id, InternetAccess.Unobserved))
    }
}
