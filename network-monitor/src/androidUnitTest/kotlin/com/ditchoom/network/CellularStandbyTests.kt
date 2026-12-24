@file:OptIn(InternalStandbyApi::class)

package com.ditchoom.network

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The shared request's lifecycle, against a recording [StandbyRegistrar]: one registration however many
 * holders, released with the last one, never leaked by a release racing the registration, and a
 * refusal that stays visible while it is held.
 *
 * Robolectric only because `ConnectivityManager.NetworkCallback` and `NetworkCapabilities` are framework
 * classes; the platform is not consulted here. [CellularStandbyPlatformTests] covers the real
 * `ConnectivityManager` calls.
 */
@RunWith(RobolectricTestRunner::class)
class CellularStandbyTests {
    private class RecordingRegistrar(
        private val refuse: CellularStandbyRefusal? = null,
        override val radio: NetworkKind.Radio = NetworkKind.Cellular,
    ) : StandbyRegistrar {
        val registered = mutableListOf<ConnectivityManager.NetworkCallback>()
        val unregistered = mutableListOf<ConnectivityManager.NetworkCallback>()
        val waits = mutableListOf<StandbyWait>()

        /** Runs inside [register], before it returns: the window a concurrent release can land in. */
        var duringRegister: () -> Unit = {}

        override fun register(
            callback: ConnectivityManager.NetworkCallback,
            wait: StandbyWait,
        ): StandbyRegistrar.Outcome {
            duringRegister()
            waits += wait
            return when (refuse) {
                null -> {
                    registered += callback
                    StandbyRegistrar.Outcome.Registered
                }
                else -> StandbyRegistrar.Outcome.Refused(refuse)
            }
        }

        override fun unregister(callback: ConnectivityManager.NetworkCallback) {
            assertTrue(callback in registered, "unregistered a callback that was never registered")
            unregistered += callback
        }

        var saver = DataSaver.Off

        override fun dataSaver(): DataSaver = saver
    }

    @Test
    fun theFirstHoldRegistersOneRequestAndTheLastReleaseUnregistersIt() {
        val registrar = RecordingRegistrar()
        val standby = CellularStandby(registrar)
        assertSame(CellularStandbyState.Released, standby.state.value)

        val first = standby.hold()
        val second = standby.hold()
        assertEquals(1, registrar.registered.size, "two holders must share one request")
        assertEquals(2, assertIs<CellularStandbyState.Requesting>(standby.state.value).holders)

        first.close()
        assertEquals(0, registrar.unregistered.size, "a remaining holder keeps the request")
        assertEquals(1, assertIs<CellularStandbyState.Requesting>(standby.state.value).holders)

        second.close()
        assertEquals(registrar.registered, registrar.unregistered, "the last release must unregister the request")
        assertSame(CellularStandbyState.Released, standby.state.value)
    }

    /** No network came: the platform ends a bounded request by itself, so nothing is left to unregister. */
    @Test
    fun aBoundedRequestThatEndedByItselfIsNotUnregisteredAndTheNextHoldAsksAfresh() {
        val registrar = RecordingRegistrar()
        val standby = CellularStandby(registrar)
        val first = standby.hold(BRIEF)
        assertEquals<List<StandbyWait>>(listOf(BRIEF), registrar.waits)
        registrar.registered.single().onUnavailable()
        assertEquals(1, registrar.registered.size, "asked again for a hold whose wait is over")

        val second = standby.hold(BRIEF)
        assertEquals<List<StandbyWait>>(listOf(BRIEF, BRIEF), registrar.waits)
        first.close()
        second.close()
        assertEquals(registrar.registered.drop(1), registrar.unregistered)
        assertSame(CellularStandbyState.Released, standby.state.value)
    }

    /** A hold without a bound that joined a bounded request keeps asking once that one ends, whichever came first. */
    @Test
    fun aHoldWithoutABoundOutlivesTheBoundedRequestItJoined() {
        val registrar = RecordingRegistrar()
        val standby = CellularStandby(registrar)
        val brief = standby.hold(BRIEF)
        val kept = standby.hold()
        assertEquals(1, registrar.registered.size)
        registrar.registered.single().onUnavailable()
        assertEquals<List<StandbyWait>>(listOf(BRIEF, StandbyWait.Unbounded), registrar.waits)
        val network = ShadowNetwork.newInstance(CELL_NET_ID)
        registrar.registered.last().onCapabilitiesChanged(network, cellular(validated = true))
        assertEquals(2, assertIs<CellularStandbyState.Attached>(standby.state.value).holders)
        brief.close()
        kept.close()
        assertEquals(registrar.registered.drop(1), registrar.unregistered)
    }

    @Test
    fun aHoldWithoutABoundAsksAfreshWhenTheRequestItFindsIsOver() {
        val registrar = RecordingRegistrar()
        val standby = CellularStandby(registrar)
        standby.hold(BRIEF)
        registrar.registered.single().onUnavailable()
        standby.hold()
        assertEquals<List<StandbyWait>>(listOf(BRIEF, StandbyWait.Unbounded), registrar.waits)
    }

    /** A request that fails in a way nobody knows is thrown to the caller, who then holds nothing; the next hold asks again. */
    @Test
    fun aRequestThatThrowsLeavesNoHoldBehind() {
        val registrar = RecordingRegistrar()
        val standby = CellularStandby(registrar)
        registrar.duringRegister = { error("the platform said something new") }
        assertFailsWith<IllegalStateException> { standby.hold() }
        assertSame(CellularStandbyState.Released, standby.state.value)
        registrar.duringRegister = {}
        standby.hold().close()
        assertEquals(1, registrar.registered.size)
        assertEquals(registrar.registered, registrar.unregistered)
    }

    @Test
    fun closingOneHoldTwiceReleasesItOnce() {
        val registrar = RecordingRegistrar()
        val standby = CellularStandby(registrar)
        val kept = standby.hold()
        val closedTwice = standby.hold()

        closedTwice.close()
        closedTwice.close()

        assertEquals(1, assertIs<CellularStandbyState.Requesting>(standby.state.value).holders)
        assertEquals(0, registrar.unregistered.size, "a second close must not release the other holder's claim")
        kept.close()
        assertSame(CellularStandbyState.Released, standby.state.value)
    }

    @Test
    fun aHoldAfterTheLastReleaseRegistersAFreshRequest() {
        val registrar = RecordingRegistrar()
        val standby = CellularStandby(registrar)
        standby.hold().close()
        standby.hold()

        assertEquals(2, registrar.registered.size)
        assertNotSame(registrar.registered[0], registrar.registered[1], "a retired callback must never be registered again")
    }

    @Test
    fun aReleaseThatLandsWhileTheRequestIsBeingRegisteredStillUnregistersIt() {
        val registrar = RecordingRegistrar()
        val standby = CellularStandby(registrar)
        // The platform call has not returned when the only holder releases: the release sees a
        // registration that is not registered yet and cannot unregister it itself.
        registrar.duringRegister = {
            registrar.duringRegister = {}
            assertIs<CellularStandbyState.Requesting>(standby.state.value)
            standby.release(StandbyWait.Unbounded)
        }
        standby.hold()

        assertSame(CellularStandbyState.Released, standby.state.value)
        assertEquals(1, registrar.registered.size)
        assertEquals(registrar.registered, registrar.unregistered, "the request outlived its last holder")
    }

    @Test
    fun aRefusalIsHeldAsATypedStateAndClearsWithTheLastHolder() {
        val registrar = RecordingRegistrar(refuse = CellularStandbyRefusal.NoApplicationContext)
        val standby = CellularStandby(registrar)

        val first = standby.hold()
        val second = standby.hold()
        val refused = assertIs<CellularStandbyState.Refused>(standby.state.value)
        assertSame(CellularStandbyRefusal.NoApplicationContext, refused.reason)
        assertEquals(2, refused.holders)

        first.close()
        second.close()
        assertSame(CellularStandbyState.Released, standby.state.value)
        assertEquals(0, registrar.unregistered.size, "nothing was registered, so nothing may be unregistered")
    }

    @Test
    fun theNetworkThePlatformProducesIsPublishedAndWithdrawnWhenLost() {
        val registrar = RecordingRegistrar()
        val standby = CellularStandby(registrar)
        standby.hold()
        val callback = registrar.registered.single()
        val network = ShadowNetwork.newInstance(CELL_NET_ID)

        callback.onCapabilitiesChanged(network, cellular(validated = true))
        val attached = assertIs<CellularStandbyState.Attached>(standby.state.value)
        assertSame(network, attached.network)
        val link = assertIs<NetworkState.Routable>(attached.link)
        assertEquals(NetworkKind.Cellular, assertIs<NetworkId.Link>(link.id).kind)
        assertSame(InternetAccess.Observed.Confirmed, link.internet)

        callback.onLost(network)
        assertEquals(1, assertIs<CellularStandbyState.Requesting>(standby.state.value).holders)
    }

    /** At home, roaming, Data Saver on, and blocked for this app and freed again: each is told with the network. */
    @Test
    fun theUseOfTheNetworkFollowsRoamingDataSaverAndTheAppsBlock() {
        val registrar = RecordingRegistrar()
        val standby = CellularStandby(registrar)
        standby.hold()
        val callback = registrar.registered.single()
        val network = ShadowNetwork.newInstance(CELL_NET_ID)

        fun use() = assertIs<CellularStandbyState.Attached>(standby.state.value).use
        val home = cellular(validated = true).also { shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) }
        val roaming = cellular(validated = true).also { shadowOf(it).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) }

        callback.onCapabilitiesChanged(network, home)
        assertSame(NetworkUse.Home, use())
        callback.onCapabilitiesChanged(network, roaming)
        assertSame(NetworkUse.Roaming, use())
        callback.onBlockedStatusChanged(network, true)
        assertSame(NetworkUse.Forbidden, use())
        callback.onBlockedStatusChanged(network, false)
        assertSame(NetworkUse.Roaming, use())
        registrar.saver = DataSaver.On
        callback.onCapabilitiesChanged(network, home)
        assertSame(NetworkUse.Forbidden, use())
    }

    @Test
    fun dataSaverIsKnownBeforeAnythingIsAskedOfThePlatform() {
        val registrar = RecordingRegistrar()
        val standby = CellularStandby(registrar)
        assertSame(NetworkUse.Home, standby.useAhead())
        registrar.saver = DataSaver.On
        assertSame(NetworkUse.Forbidden, standby.useAhead())
        assertEquals(0, registrar.registered.size)
    }

    /** A phone's hotspot is Wi-Fi and metered: Data Saver forbids it, and a block of the app forbids any. */
    @Test
    fun theUseOfAWifiNetworkFollowsDataSaverAndTheAppsBlock() {
        val registrar = RecordingRegistrar(radio = NetworkKind.Wifi)
        val standby = CellularStandby(registrar)
        standby.hold()
        val callback = registrar.registered.single()
        val network = ShadowNetwork.newInstance(CELL_NET_ID)

        fun wifi(metered: Boolean) =
            ShadowNetworkCapabilities.newInstance().also {
                shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                for (has in listOf(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET,
                    NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING,
                    NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED,
                )) {
                    shadowOf(it).addCapability(has)
                }
                if (metered) {
                    shadowOf(it).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                } else {
                    shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                }
            }

        fun attached() = assertIs<CellularStandbyState.Attached>(standby.state.value)
        registrar.saver = DataSaver.On
        assertSame(NetworkUse.Home, standby.useAhead())
        callback.onCapabilitiesChanged(network, wifi(metered = false))
        assertSame(NetworkUse.Home, attached().use)
        assertEquals(NetworkKind.Wifi, assertIs<NetworkId.Link>(attached().link.networkId).kind)
        callback.onCapabilitiesChanged(network, wifi(metered = true))
        assertSame(NetworkUse.Forbidden, attached().use)
        registrar.saver = DataSaver.Off
        callback.onCapabilitiesChanged(network, wifi(metered = true))
        assertSame(NetworkUse.Home, attached().use)
        callback.onBlockedStatusChanged(network, true)
        assertSame(NetworkUse.Forbidden, attached().use)
    }

    @Test
    fun aCallbackFromARetiredRequestChangesNothing() {
        val registrar = RecordingRegistrar()
        val standby = CellularStandby(registrar)
        standby.hold().close()
        val retired = registrar.registered.single()
        standby.hold()

        retired.onCapabilitiesChanged(ShadowNetwork.newInstance(CELL_NET_ID), cellular(validated = true))

        assertIs<CellularStandbyState.Requesting>(standby.state.value, "a stale callback attached a network nobody requested")
    }

    @Test
    fun concurrentHoldsAndReleasesRegisterAndUnregisterInPairs() {
        val registered = AtomicInteger()
        val unregistered = AtomicInteger()
        val registrar =
            object : StandbyRegistrar {
                override val radio = NetworkKind.Cellular

                override fun register(
                    callback: ConnectivityManager.NetworkCallback,
                    wait: StandbyWait,
                ): StandbyRegistrar.Outcome {
                    registered.incrementAndGet()
                    return StandbyRegistrar.Outcome.Registered
                }

                override fun unregister(callback: ConnectivityManager.NetworkCallback) {
                    unregistered.incrementAndGet()
                }

                override fun dataSaver(): DataSaver = DataSaver.Off
            }
        val standby = CellularStandby(registrar)
        val threads = 8
        val rounds = 2_000
        val start = CyclicBarrier(threads)
        val done = CountDownLatch(threads)
        repeat(threads) {
            thread {
                start.await()
                repeat(rounds) { standby.hold().close() }
                done.countDown()
            }
        }
        assertTrue(done.await(60, TimeUnit.SECONDS), "the holders did not finish")

        assertSame(CellularStandbyState.Released, standby.state.value)
        assertEquals(registered.get(), unregistered.get(), "every registered request must be unregistered exactly once")
        assertTrue(registered.get() >= 1)
    }

    private fun cellular(validated: Boolean): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().also {
            shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (validated) shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
            }
        }

    private companion object {
        const val CELL_NET_ID = 7
        val BRIEF = StandbyWait.AtMost(30.seconds)
    }
}
