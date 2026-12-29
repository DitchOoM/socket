package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AroundVpn
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.udp.SocketPin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * While the default network is a VPN, everything a client sends goes through it: no other network is claimed and no
 * socket is pinned beside it, whichever link the caller keeps and whichever radio the VPN runs over. Real core and feed,
 * virtual time.
 */
class StandbyVpnTests {
    @Test
    fun aDeadPathUnderAVpnIsNeverLeftForARadio() {
        for (vpn in VPNS) {
            for (link in ASKING) {
                standbyRun(STANDBY_OPTIONS.withStandbyLink(link), attached = false) { run ->
                    run.monitor.names(vpn)
                    run.standby.attach(otherThan(vpn))
                    run.pair.runFor(3.seconds)
                    run.pair.defaultDark = true
                    run.pair.runFor(20.seconds)
                    assertEquals(0, run.pinned, "$link left the VPN $vpn")
                    assertIs<SocketPin.Default>(run.carried.pin)
                    assertEquals(run.standby.holds, run.standby.releases, "$link holds a radio under the VPN $vpn")
                }
            }
        }
    }

    /** A VPN that comes up while the standby link carries takes the connection back, and the hold ends. */
    @Test
    fun aVpnThatComesUpTakesTheConnectionOffTheRadio() {
        for (link in ASKING) {
            standbyRun(STANDBY_OPTIONS.withStandbyLink(link)) { run ->
                run.onStandby()
                // Slower than a way back off the radio may be: into a VPN it is taken all the same.
                run.pair.defaultSlower = 280.milliseconds
                run.pair.defaultDark = false
                run.route = RouteSource.Resolved("127.0.0.2")
                run.monitor.names(VPNS.first())
                run.pair.runUntil(within = 2.seconds) { run.carried.pin is SocketPin.Default }
                assertIs<SocketPin.Default>(run.carried.pin, "$link stayed outside the VPN")
                run.pair.runFor(1.seconds)
                assertEquals(1, run.standby.releases, "$link kept the radio under a VPN")
                run.pair.defaultDark = true
                run.pair.runFor(10.seconds)
                assertEquals(1, run.pinned, "$link left the VPN")
            }
        }
    }

    /** The app's word lets a silent VPN be left for mobile, and the connection is back in the VPN once that answers. */
    @Test
    fun aSilentVpnIsLeftForMobileWithTheAppsWord() =
        standbyRun(STANDBY_OPTIONS.withStandbyLink(StandbyLink.OnDemand), around = AroundVpn.Allowed) { run ->
            run.monitor.names(VPNS.first())
            run.pair.runFor(3.seconds)
            assertEquals(0, run.standby.holds, "a VPN that answers was left")
            run.onStandby()
            assertEquals(0, run.pair.heldBack)
            run.returned()
            assertIs<SocketPin.Default>(run.carried.pin)
        }

    /** The VPN comes up and nothing answers in it yet: the radio's socket sends nothing meanwhile, and nothing is lost for the app. */
    @Test
    fun aRadiosSocketSendsNothingFromTheMomentAVpnIsUp() =
        standbyRun(STANDBY_OPTIONS.withStandbyLink(StandbyLink.OnDemand)) { run ->
            run.onStandby()
            assertEquals(0, run.pair.heldBack)
            run.route = RouteSource.Resolved("127.0.0.2")
            run.monitor.names(VPNS.first())
            run.pair.runFor(3.seconds)
            assertTrue(run.pair.heldBack > 0, "it went on around the VPN")
            val before = run.answers
            run.pair.defaultDark = false
            run.pair.runUntil(within = 20.seconds) { run.answers > before }
            assertIs<SocketPin.Default>(run.carried.pin)
        }

    /** The VPN goes again before the path is given up: the radio carries on. */
    @Test
    fun aRadioCarriesAgainOnceTheVpnIsGone() =
        standbyRun(STANDBY_OPTIONS.withStandbyLink(StandbyLink.OnDemand)) { run ->
            run.onStandby()
            run.monitor.names(VPNS.first())
            run.pair.runFor(2.seconds)
            val before = run.answers
            run.monitor.names(STANDBY_WIFI)
            run.pair.runUntil(within = 20.seconds) { run.answers > before }
        }

    /** The VPN ends: the link the caller asked to keep is held again, with no new ask. */
    @Test
    fun aKeptLinkIsHeldAgainOnceTheVpnEnds() =
        standbyRun { run ->
            run.pair.runFor(1.seconds)
            assertEquals(1, run.standby.holds)
            run.monitor.names(VPNS.first())
            run.pair.runFor(1.seconds)
            assertEquals(1, run.standby.releases, "held under a VPN")
            run.monitor.names(STANDBY_WIFI)
            run.pair.runFor(1.seconds)
            assertEquals(2, run.standby.holds, "not held again after the VPN")
            run.onStandby()
        }

    /** A default network of no name may be a VPN, so it is treated as one. */
    @Test
    fun aDefaultNetworkOfNoNameIsNotLeftForARadio() =
        standbyRun(STANDBY_OPTIONS.withStandbyLink(StandbyLink.OnDemand)) { run ->
            run.monitor.state.value = NetworkState.Routable(NetworkId.Unidentified, InternetAccess.Observed.Confirmed)
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runFor(10.seconds)
            assertEquals(0, run.standby.holds)
            assertEquals(0, run.pinned)
        }

    private fun otherThan(vpn: NetworkId): NetworkId = if (vpn == VPN_OVER_CELLULAR) STANDBY_WIFI else STANDBY_CELLULAR

    private companion object {
        val VPN_OVER_CELLULAR = NetworkId.Link(NetworkKind.Vpn(setOf(NetworkKind.Cellular)), 8L)
        val VPNS =
            listOf(
                NetworkId.Link(NetworkKind.Vpn(setOf(NetworkKind.Wifi)), 7L),
                VPN_OVER_CELLULAR,
                NetworkId.KindOnly(NetworkKind.Vpn()),
            )
        val ASKING = listOf(StandbyLink.KeepReady, StandbyLink.OnDemand, StandbyLink.OnDemandNotRoaming)
    }
}
