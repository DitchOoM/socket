package com.ditchoom.tcp

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.open
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** With mobile attached beside the default network, a monitor knows both in its first reading, on the real system service. */
@RunWith(AndroidJUnit4::class)
class AndroidFirstNetworksInstrumentedTest {
    private val manager = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(ConnectivityManager::class.java)

    @Test
    fun theFirstReadingNamesTheNetworkBesideTheDefault() {
        val attached = CompletableFuture<Network>()
        val holding =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    attached.complete(network)
                }

                override fun onUnavailable() {
                    attached.cancel(false)
                }
            }
        val request =
            NetworkRequest
                .Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
        manager.requestNetwork(request, holding, ATTACH_MILLIS)
        try {
            // swallowed-cause-ok: that none came in time is said by the skip below
            val mobile = runCatching { attached.get(ATTACH_MILLIS + 5_000L, TimeUnit.MILLISECONDS) }.getOrNull()
            if (mobile == null || mobile == manager.activeNetwork) {
                val why = "no mobile network beside the default one: mobile=$mobile default=${manager.activeNetwork}"
                recordSkip(
                    AndroidFirstNetworksInstrumentedTest::class,
                    SkipReason.TransportUnavailable(why),
                    SkipGate.HostCannotProvideIt("a mobile network beside another"),
                )
                assumeTrue(why, false)
            }
            val id = NetworkId.Link(NetworkKind.Cellular, checkNotNull(mobile).networkHandle)
            val known = (1..STARTS).count { id in networksOfAFirstReading() }
            assertEquals("starts of a monitor that knew mobile at once", STARTS, known)
        } finally {
            manager.unregisterNetworkCallback(holding)
        }
    }

    private fun networksOfAFirstReading(): Set<NetworkId> =
        runBlocking {
            val monitor = NetworkMonitor.open()
            val first = monitor.linkAddresses.value
            monitor.close()
            when (first) {
                is LinkAddresses.Reported -> first.byLink.filterValues { it.isNotEmpty() }.keys
                else -> emptySet()
            }
        }

    private companion object {
        const val STARTS = 20
        const val ATTACH_MILLIS = 20_000
    }
}
