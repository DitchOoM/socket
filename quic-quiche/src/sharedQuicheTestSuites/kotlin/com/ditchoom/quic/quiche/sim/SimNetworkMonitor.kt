package com.ditchoom.quic.quiche.sim

import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpParse
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.MonitorCapability
import com.ditchoom.network.MonitorMechanism
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.network.ReachResolution
import com.ditchoom.network.asLinkAddress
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
                    literals.mapTo(LinkedHashSet()) { (IpAddress.parse(it) as IpParse.Parsed).address.asLinkAddress() }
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
                is NetworkState.Routable -> NetworkState.Routable(id = value, internet = current.internet)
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
