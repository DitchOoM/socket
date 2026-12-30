package com.ditchoom.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkRequest
import android.os.Build
import org.junit.After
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
import kotlin.test.assertIs
import kotlin.test.assertSame

/** An app that already holds its 100 network callbacks: Android answers one more with an exception of a class it hides. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.P], shadows = [FullConnectivityManager::class])
class NetworkCallbackLimitTests {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @After
    fun clearCapturedContext() = NetworkMonitor.forgetAndroidApplicationContext()

    @Test
    fun thePlatformsMonitorPollsWhenNoCallbackIsLeft() {
        NetworkMonitor.installAndroidApplicationContext(context)
        val monitor = platformNetworkMonitor()
        try {
            assertIs<MonitorMechanism.Polled>(monitor.capability.mechanism)
        } finally {
            monitor.close()
        }
    }

    @Test
    fun aMonitorMadeByHandSaysWhatIsUsedUp() {
        val refused = assertFailsWith<NetworkCallbackLimitReached> { NetworkMonitor.android(context) }
        assertEquals(TOO_MANY_REQUESTS_CLASS, refused.cause?.javaClass?.name)
    }

    @Test
    fun aStandbyHoldIsRefusedAndTheNextAsksAgain() {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val standby = CellularStandby(ConnectivityManagerRegistrar(manager, NetworkKind.Cellular))
        repeat(2) {
            val hold = standby.hold()
            val refused = assertIs<CellularStandbyState.Refused>(standby.state.value)
            assertIs<CellularStandbyRefusal.TooManyRequests>(refused.reason)
            hold.close()
            assertSame(CellularStandbyState.Released, standby.state.value)
        }
    }
}

@Implements(ConnectivityManager::class)
class FullConnectivityManager : ShadowConnectivityManager() {
    @Implementation
    override fun registerDefaultNetworkCallback(networkCallback: ConnectivityManager.NetworkCallback?): Unit = throw tooMany()

    @Implementation
    override fun requestNetwork(
        request: NetworkRequest?,
        networkCallback: ConnectivityManager.NetworkCallback?,
    ): Unit = throw tooMany()

    private fun tooMany(): RuntimeException =
        Class
            .forName(TOO_MANY_REQUESTS_CLASS)
            .getDeclaredConstructor()
            .apply { isAccessible = true }
            .newInstance() as RuntimeException
}
