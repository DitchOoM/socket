package com.ditchoom.network

import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.ditchoom.address.IpAddress
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import kotlin.test.assertEquals

/**
 * A phone back on its Wi-Fi: Wi-Fi is the default network, and mobile ends two seconds after Android has said so, to those that listen to
 * every network only. The callbacks are fired in the order a phone fired them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [RecordingConnectivityManager::class])
class AndroidEveryNetworkTests {
    private val wifi = ShadowNetwork.newInstance(21)
    private val mobile = ShadowNetwork.newInstance(22)
    private val wifiId = NetworkId.Link(NetworkKind.Wifi, wifi.networkHandle)
    private val mobileId = NetworkId.Link(NetworkKind.Cellular, mobile.networkHandle)

    /** A monitor, and the callbacks it has registered: [every] is empty for one that listens to the default network only. */
    private class Callbacks(
        val monitor: NetworkMonitor,
        val default: ConnectivityManager.NetworkCallback,
        val every: List<ConnectivityManager.NetworkCallback>,
    )

    private fun withMonitor(
        refusal: RuntimeException? = null,
        there: () -> Unit = {},
        block: Callbacks.() -> Unit,
    ) {
        RecordingConnectivityManager.reset()
        there()
        RecordingConnectivityManager.refuses = refusal
        val monitor = NetworkMonitor.android(RuntimeEnvironment.getApplication())
        try {
            Callbacks(
                monitor,
                RecordingConnectivityManager.defaultCallbacks.single(),
                RecordingConnectivityManager.requestCallbacks.toList(),
            ).block()
        } finally {
            monitor.close()
            RecordingConnectivityManager.refuses = null
        }
    }

    private fun capabilities(transport: Int): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().also {
            shadowOf(it).addTransportType(transport)
            shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
            // Those of an ordinary network, which every request asks for by itself.
            for (usual in NetworkRequest.Builder().build().capabilities) shadowOf(it).addCapability(usual)
        }

    private fun addresses(vararg cidrs: String): LinkProperties =
        LinkProperties().also { properties ->
            val each = cidrs.map { ReflectionHelpers.callConstructor(LinkAddress::class.java, ClassParameter.from(String::class.java, it)) }
            ReflectionHelpers.callInstanceMethod<Any>(properties, "setLinkAddresses", ClassParameter.from(Collection::class.java, each))
        }

    private fun ConnectivityManager.NetworkCallback.tell(
        network: Network,
        transport: Int,
        vararg cidrs: String,
    ) {
        onAvailable(network)
        onCapabilitiesChanged(network, capabilities(transport))
        onLinkPropertiesChanged(network, addresses(*cidrs))
    }

    private fun Callbacks.links() = (monitor.linkAddresses.value as LinkAddresses.Reported).byLink

    /** What Android holds as an app starts: Wi-Fi, the default network, and beside it mobile, of which [besideIs] what it can do. */
    private fun twoNetworks(besideIs: NetworkCapabilities = capabilities(NetworkCapabilities.TRANSPORT_CELLULAR)) {
        val system = shadowOf(RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java))
        system.setNetworkCapabilities(wifi, capabilities(NetworkCapabilities.TRANSPORT_WIFI))
        system.setLinkProperties(wifi, addresses("10.0.0.7/24"))
        system.setNetworkCapabilities(mobile, besideIs)
        system.setLinkProperties(mobile, addresses("2001:db8:5::1/64"))
        RecordingConnectivityManager.there = listOf(wifi, mobile)
    }

    private val both =
        mapOf<NetworkId, Set<IpAddress>>(
            wifiId to setOf(IpAddress("10.0.0.7")),
            mobileId to setOf(IpAddress("2001:db8:5::1")),
        )

    /** Before the platform has called back once: a socket opened now can be tied to the network its address is on. */
    @Test
    fun everyNetworkIsKnownFromTheStart() =
        withMonitor(there = ::twoNetworks) {
            assertEquals(both, links())
            assertEquals(NetworkState.Routable(wifiId, InternetAccess.Observed.Confirmed), monitor.state.value)
            assertEquals(0L, monitor.observationCount.value, "a reading at the start is no word of the platform's")
        }

    /** Mobile ended after it was read and before the callback stood, so no one tells of its end: the callback's first words are of Wi-Fi alone. */
    @Test
    fun aNetworkThatEndedAsTheMonitorStartedIsForgottenWithTheNextWord() =
        withMonitor(there = ::twoNetworks) {
            for (c in every + default) c.tell(wifi, NetworkCapabilities.TRANSPORT_WIFI, "10.0.0.7/24")
            assertEquals(both, links(), "mobile may be the next one told of")
            for (c in every) c.onCapabilitiesChanged(wifi, capabilities(NetworkCapabilities.TRANSPORT_WIFI))
            assertEquals(both - mobileId, links())
        }

    /** The same, told of by the first words: it stays until it is lost. */
    @Test
    fun aNetworkReadAtTheStartAndToldOfStaysUntilItEnds() =
        withMonitor(there = ::twoNetworks) {
            backOnWifi()
            for (c in every) c.onCapabilitiesChanged(wifi, capabilities(NetworkCapabilities.TRANSPORT_WIFI))
            assertEquals(both, links())
            for (c in every) c.onLost(mobile)
            assertEquals(both - mobileId, links())
        }

    /** A network the callback would never tell of (a carrier's own, for picture messages) is not one to know at the start either. */
    @Test
    fun aNetworkThatLeadsNowhereForAppsIsNotRead() =
        withMonitor(there = { twoNetworks(ShadowNetworkCapabilities.newInstance().also { shadowOf(it).addTransportType(0) }) }) {
            assertEquals(both - mobileId, links())
        }

    @Test
    fun withoutRoomForASecondCallbackNoNetworkIsKeptThatNobodyWouldTellTheEndOf() =
        withMonitor(refusal = tooManyRequests(), there = ::twoNetworks) {
            assertEquals(both - mobileId, links())
        }

    private fun Callbacks.backOnWifi() {
        for (c in every + default) c.tell(mobile, NetworkCapabilities.TRANSPORT_CELLULAR, "2001:db8:5::1/64")
        for (c in every + default) c.tell(wifi, NetworkCapabilities.TRANSPORT_WIFI, "10.0.0.7/24")
    }

    /** From the warning on it carries for as long as the system gave it, and until it is lost its address is one of the host's. */
    @Test
    fun mobileBesideWifiKeepsItsAddressUntilItEnds() =
        withMonitor {
            backOnWifi()
            val both =
                mapOf<NetworkId, Set<IpAddress>>(
                    wifiId to setOf(IpAddress("10.0.0.7")),
                    mobileId to setOf(IpAddress("2001:db8:5::1")),
                )
            assertEquals(both, links())
            val state = monitor.state.value

            for (c in every) c.onLosing(mobile, 2_000)
            assertEquals(both, links())
            assertEquals(state, monitor.state.value)

            for (c in every) c.onLost(mobile)
            assertEquals(both - mobileId, links())
            assertEquals(state, monitor.state.value, "the network the system sends by is the same")
        }

    @Test
    fun aNetworkBesideTheDefaultOneNeverChangesTheState() =
        withMonitor {
            backOnWifi()
            val state = monitor.state.value
            val spoken = monitor.observationCount.value
            for (c in every) {
                c.onCapabilitiesChanged(mobile, capabilities(NetworkCapabilities.TRANSPORT_CELLULAR))
                c.onLost(mobile)
            }
            assertEquals(state, monitor.state.value)
            assertEquals(spoken, monitor.observationCount.value)
        }

    /** When nobody would tell of its end, a network is forgotten when another one takes its place. */
    @Test
    fun aNetworkOnlyTheDefaultCallbackKnewIsForgottenWithTheNextOne() =
        withMonitor {
            default.tell(mobile, NetworkCapabilities.TRANSPORT_CELLULAR, "2001:db8:5::1/64")
            default.tell(wifi, NetworkCapabilities.TRANSPORT_WIFI, "10.0.0.7/24")
            assertEquals(setOf<NetworkId>(wifiId), links().keys)
        }

    /** The application holds all the callbacks Android gives it. The monitor goes on with the one it has, and closes only that. */
    @Test
    fun withoutRoomForASecondCallbackItListensToTheDefaultNetwork() {
        withMonitor(refusal = tooManyRequests()) {
            assertEquals(emptyList(), every)
            backOnWifi()
            assertEquals(mapOf<NetworkId, Set<IpAddress>>(wifiId to setOf(IpAddress("10.0.0.7"))), links())
            assertEquals(NetworkState.Routable(wifiId, InternetAccess.Observed.Confirmed), monitor.state.value)
            default.onLost(wifi)
            assertEquals(emptyMap(), links())
            assertEquals(NetworkState.Offline, monitor.state.value)
        }
        assertEquals(1, RecordingConnectivityManager.unregistrations)
    }

    /** The platform's own class, which the SDK hides. */
    private fun tooManyRequests(): RuntimeException =
        ReflectionHelpers.callConstructor(Class.forName(TOO_MANY_REQUESTS_CLASS)) as RuntimeException

    @Test
    fun aVpnIsHeardAsWell() =
        withMonitor {
            assertEquals(
                listOf(false),
                RecordingConnectivityManager.requests.map { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) },
            )
        }
}
