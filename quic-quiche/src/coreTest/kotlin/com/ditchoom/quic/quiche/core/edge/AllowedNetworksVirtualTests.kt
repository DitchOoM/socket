package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.InterfaceKind
import com.ditchoom.network.NetworkId
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.udp.SocketPin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A connection that may use only some networks, on a device that loses one and has others: a real core pair on virtual time, its network feed real. */
class AllowedNetworksVirtualTests {
    private val onlyWifi = AllowedNetworks.only(InterfaceKind.Wifi)
    private val notMobile = AllowedNetworks.allBut(InterfaceKind.Cellular)

    /** Wi-Fi stops answering, mobile is there and free: the connection asks for no mobile, opens nothing on it, and goes on when Wi-Fi answers. */
    @Test
    fun aConnectionOfWifiOnlySitsASilenceOutWithMobileThere() {
        for (link in listOf(StandbyLink.OnDemand, StandbyLink.KeepReady)) {
            standbyRun(STANDBY_OPTIONS.withStandbyLink(link), networks = onlyWifi) { run ->
                run.pair.runFor(1.seconds)
                run.pair.defaultDark = true
                run.pair.runFor(5.seconds)
                assertEquals(0 to 0, run.standby.holds to run.pinned, "$link: mobile was asked for, or a socket was put on it")
                run.pair.defaultDark = false
                val before = run.answers
                run.pair.runUntil(within = RETURNS) { run.answers > before }
            }
        }
    }

    /** Wi-Fi is gone for good and the system is on mobile: nothing is opened there, and the connection ends by its idle time, as without any network. */
    @Test
    fun aConnectionOfWifiOnlyEndsByItsIdleTimeWhenWifiDoesNotComeBack() =
        standbyRun(networks = onlyWifi) { run ->
            run.pair.runFor(1.seconds)
            run.pair.defaultDark = true
            run.monitor.names(STANDBY_CELLULAR)
            run.route = RouteSource.Resolved("127.0.0.2")
            run.pair.runFor(2.minutes)
            assertNotNull(
                run.pair.client.connection
                    .end(),
            )
            assertEquals(emptyList(), run.pair.pins, "a socket was opened where the connection may not go")
            assertEquals(0, run.standby.holds)
        }

    /** The system moves from Wi-Fi to mobile and then to a cable: a connection that may not use mobile makes one move, onto the cable. */
    @Test
    fun aConnectionOfAllButMobileFollowsTheSystemPastMobile() =
        standbyRun(networks = notMobile) { run ->
            run.pair.runFor(1.seconds)
            run.route = RouteSource.Resolved("127.0.0.2")
            run.monitor.names(STANDBY_CELLULAR)
            run.pair.runFor(3.seconds)
            assertEquals(emptyList(), run.pair.pins, "it followed the system onto mobile")
            run.route = RouteSource.Resolved("127.0.0.3")
            run.monitor.names(STANDBY_ETHERNET)
            run.pair.runUntil(within = RETURNS) { run.carried.network == STANDBY_ETHERNET }
            assertIs<SocketPin.Default>(run.carried.pin)
            assertEquals(0, run.pinned)
        }

    /** The same device, the same silence, every network allowed: the connection does go to mobile, so the cases above prove something. */
    @Test
    fun aConnectionOfEveryNetworkGoesToMobile() =
        standbyRun { run ->
            run.onStandby()
            assertTrue(run.standby.holds > 0)
            assertEquals<NetworkId>(STANDBY_CELLULAR, run.carried.network)
        }

    private companion object {
        val RETURNS = 30.seconds
    }
}
