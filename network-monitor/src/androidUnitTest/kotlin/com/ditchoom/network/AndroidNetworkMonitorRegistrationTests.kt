package com.ditchoom.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowConnectivityManager
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * Pins *which* `ConnectivityManager` registration the monitor uses, because that choice — not the
 * callback body — is what fixes the VPN-teardown bug.
 *
 * The bug: with `registerNetworkCallback(INTERNET request)` the platform calls `onLost` "for each
 * network which no longer satisfies the criteria of the callback". A VPN carries
 * NET_CAPABILITY_INTERNET, so it became the tracked network; when it dropped, `onLost` fired and the
 * monitor published UNAVAILABLE — while the Wi-Fi underneath was still up and, being unchanged, sent no
 * callback of its own. Every VPN disconnect made the monitor claim the device was offline.
 *
 * With `registerDefaultNetworkCallback` the platform instead guarantees `onLost` is "only invoked
 * against the last network returned by onAvailable() when that network is lost **and no other network
 * satisfies the criteria of the request**" — the fallback to Wi-Fi arrives as `onAvailable` instead. So
 * asserting the registration mode is asserting the fix; a state-machine test cannot, because both
 * designs handle the default-network event sequence identically.
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [RecordingConnectivityManager::class])
class AndroidNetworkMonitorRegistrationTests {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun onOPlusTheMonitorTracksTheDefaultNetworkNotEveryInternetNetwork() {
        RecordingConnectivityManager.reset()

        val monitor = NetworkMonitor.android(context)
        try {
            assertEquals(
                1,
                RecordingConnectivityManager.defaultCallbackRegistrations,
                "on O+ the monitor must registerDefaultNetworkCallback — this is what stops a VPN " +
                    "teardown from stranding it at UNAVAILABLE over a live Wi-Fi link",
            )
            assertEquals(
                listOf(true),
                RecordingConnectivityManager.requests.map { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) },
                "one more callback hears the end of the networks beside it; it has no say in the state " +
                    "(AndroidEveryNetworkTests), or the VPN-teardown bug would be back",
            )
        } finally {
            monitor.close()
        }
    }

    @Test
    fun closingTwiceUnregistersOnceInsteadOfThrowing() {
        // The platform throws IllegalArgumentException("NetworkCallback was not registered") from the
        // second unregister, so a scope teardown plus an explicit close (or two holders of a shared
        // monitor) used to crash whichever closed second. RecordingConnectivityManager reproduces that.
        RecordingConnectivityManager.reset()

        val monitor = NetworkMonitor.android(context)
        monitor.close()
        monitor.close()

        assertEquals(2, RecordingConnectivityManager.unregistrations, "each callback once, and a second close is a no-op")
    }

    @Test
    fun aRegistrationThatFailsLeavesNoCallbackBehind() {
        RecordingConnectivityManager.reset()
        val permission = SecurityException("no")
        RecordingConnectivityManager.refuses = permission
        assertSame(permission, assertFailsWith<NetworkMonitorPermissionException> { NetworkMonitor.android(context) }.cause)
        assertEquals(1, RecordingConnectivityManager.unregistrations, "the default network's callback was registered already")

        RecordingConnectivityManager.reset()
        val other = IllegalStateException("no")
        RecordingConnectivityManager.refuses = other
        assertSame(other, assertFailsWith<IllegalStateException> { NetworkMonitor.android(context) })
        assertEquals(1, RecordingConnectivityManager.unregistrations)
        RecordingConnectivityManager.reset()
    }
}

/** Records which registration entry point [AndroidNetworkMonitor] actually calls. */
@Implements(ConnectivityManager::class)
class RecordingConnectivityManager : ShadowConnectivityManager() {
    @Implementation
    override fun getActiveNetwork(): Network? = there.firstOrNull() ?: super.getActiveNetwork()

    @Implementation
    override fun getAllNetworks(): Array<Network> = if (there.isEmpty()) super.getAllNetworks() else there.toTypedArray()

    @Implementation
    override fun registerNetworkCallback(
        request: NetworkRequest?,
        networkCallback: ConnectivityManager.NetworkCallback?,
    ) {
        refuses?.let { throw it }
        requestRegistrations++
        requests += checkNotNull(request)
        requestCallbacks += checkNotNull(networkCallback)
        super.registerNetworkCallback(request, networkCallback)
    }

    @Implementation
    override fun registerDefaultNetworkCallback(networkCallback: ConnectivityManager.NetworkCallback?) {
        defaultCallbackRegistrations++
        defaultCallbacks += checkNotNull(networkCallback)
        super.registerDefaultNetworkCallback(networkCallback)
    }

    @Implementation
    override fun unregisterNetworkCallback(networkCallback: ConnectivityManager.NetworkCallback?) {
        // Platform behaviour: an unregistered callback is an error, not a no-op.
        require(unregistrations < registrations) { "NetworkCallback was not registered" }
        unregistrations++
        super.unregisterNetworkCallback(networkCallback)
    }

    companion object {
        val registrations get() = requestRegistrations + defaultCallbackRegistrations
        var unregistrations = 0
        var requestRegistrations = 0
        var defaultCallbackRegistrations = 0
        val requests = ArrayList<NetworkRequest>()

        /** Those that hear of the default network. */
        val defaultCallbacks = ArrayList<ConnectivityManager.NetworkCallback>()

        /** Those that hear of every network their request fits. */
        val requestCallbacks = ArrayList<ConnectivityManager.NetworkCallback>()

        /** The networks there are, the default one first; none: Robolectric's own. */
        var there = emptyList<Network>()

        /** What a registration for a request throws. */
        var refuses: RuntimeException? = null

        fun reset() {
            requestRegistrations = 0
            unregistrations = 0
            defaultCallbackRegistrations = 0
            requests.clear()
            defaultCallbacks.clear()
            requestCallbacks.clear()
            refuses = null
            there = emptyList()
        }
    }
}
