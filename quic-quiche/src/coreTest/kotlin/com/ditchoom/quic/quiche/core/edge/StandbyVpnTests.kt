package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.toPeerKey
import com.ditchoom.quic.quiche.withPort
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.transport.RunsBesideVpn
import com.ditchoom.transport.network.IntoVpn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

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

    /** With the app's word a VPN that comes up while the standby link carries takes the connection back, and the hold ends. */
    @Test
    fun aVpnThatComesUpTakesTheConnectionOffTheRadioWithTheAppsWord() {
        for (link in ASKING) {
            standbyRun(STANDBY_OPTIONS.withStandbyLink(link), into = IntoVpn.OnceItAnswers) { run ->
                run.onStandby()
                // Slower than a way back off the radio may be: into a VPN it is taken all the same.
                run.pair.defaultSlower = 280.milliseconds
                run.pair.defaultDark = false
                run.route = RouteSource.Resolved(VPN_ADDRESS)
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
            run.returned()
            assertIs<SocketPin.Default>(run.carried.pin)
        }

    /** The VPN comes up and nothing answers in it for longer than the idle limit: the radio carries on. Once the radio is silent the VPN is the first way tried. */
    @Test
    fun aRadioCarriesOnBesideAVpnThatLeadsNowhereAndIsLeftForItOnceSilent() =
        standbyRun(STANDBY_OPTIONS.withStandbyLink(StandbyLink.OnDemand)) { run ->
            run.onStandby()
            run.route = RouteSource.Resolved(VPN_ADDRESS)
            run.monitor.names(VPNS.first())
            run.carriesOnFor(2.minutes)
            assertIs<SocketPin.Network>(run.carried.pin)
            assertEquals(1, run.pinned, "something new was opened beside the VPN")
            run.pair.defaultDark = false
            run.pair.defaultSlower = 100.milliseconds
            run.carriesOnFor(70.seconds)
            assertIs<SocketPin.Network>(run.carried.pin, "a slower way took the connection")
            run.pair.pinnedDark = true
            run.pair.runUntil(within = 20.seconds) { run.carried.pin is SocketPin.Default }
            run.pair.runFor(1.seconds)
            run.carriesOnFor(4.seconds)
        }

    /**
     * The same of the socket the platform routes, whose path works on beside the VPN: a way into it that is no better takes nothing. The observer hears of that VPN once, and
     * of the next one.
     */
    @Test
    fun aWorkingButSlowerVpnDoesNotTakeTheConnection() =
        besideVpnRun { run ->
            val said = ArrayList<Observed>()
            val watch =
                Watch.of(
                    listOf(Observation.Live(AllLayers.Info, Observer { said += it })),
                    DrainStart { it.drain() },
                    VirtualClock(),
                )
            run.pair.client.connection.edge.watch
                .observe(assertIs<Watch.On>(watch), Where.Link("quic#client"), BufferPool.io, TestTimeSource())
            run.pair.slowerHosts[VPN_HOST] = 5.milliseconds
            for (vpn in VPNS.take(2)) {
                run.monitor.names(vpn)
                run.carriesOnFor(2.minutes)
                assertEquals(SocketTicket.FIRST, run.carried.ticket, "it moved to where it is no better")
                assertTrue(
                    run.pair.client.connection.edge.watch
                        .isBesideVpn(),
                    "a new call would begin beside the VPN",
                )
            }
            assertTrue(run.unpinned in 2..20, "the way into the VPN was asked ${run.unpinned} times")
            assertEquals(2, said.filterIsInstance<RunsBesideVpn>().size, "$said")
        }

    @Test
    fun aClearlyBetterVpnTakesTheConnection() =
        besideVpnRun { run ->
            run.pair.slowerHosts[WIFI_HOST] = 80.milliseconds
            run.carriesOnFor(4.seconds)
            run.monitor.names(VPNS.first())
            run.pair.runUntil(within = 5.seconds) { run.isInTheVpn() }
            run.carriesOnFor(4.seconds)
            assertFalse(
                run.pair.client.connection.edge.watch
                    .isBesideVpn(),
                "it is in the VPN",
            )
        }

    /** The path beside the VPN dies: the VPN's is the way on, though it was slower. */
    @Test
    fun aConnectionWhosePathDiesGoesOnInTheVpn() =
        besideVpnRun { run ->
            run.pair.slowerHosts[VPN_HOST] = 100.milliseconds
            run.monitor.names(VPNS.first())
            run.carriesOnFor(1.minutes)
            assertEquals(SocketTicket.FIRST, run.carried.ticket)
            run.pair.darkNetworks += WIFI_HOST
            run.pair.runUntil(within = 20.seconds) { run.isInTheVpn() }
            run.pair.runFor(1.seconds)
            run.carriesOnFor(4.seconds)
        }

    /** With the app's word it moves once the way into the VPN answers, however slowly; until then nothing ends and nothing stalls. */
    @Test
    fun withTheAppsWordItMovesOnceTheVpnAnswers() =
        besideVpnRun(into = IntoVpn.OnceItAnswers) { run ->
            run.pair.slowerHosts[VPN_HOST] = 100.milliseconds
            run.pair.darkHosts += VPN_HOST
            run.monitor.names(VPNS.first())
            run.carriesOnFor(2.minutes)
            assertEquals(SocketTicket.FIRST, run.carried.ticket, "it moved to where nothing answers")
            run.pair.darkHosts.clear()
            run.pair.runUntil(within = 70.seconds) { run.isInTheVpn() }
            run.carriesOnFor(4.seconds)
        }

    /** A VPN that leaves the server out: the route leaves from the connection's own address, so there is nowhere to go and nothing to say. */
    @Test
    fun aVpnThatCarriesOnlyOthersIsNoVpnBesideTheConnection() =
        besideVpnRun(into = IntoVpn.OnceItAnswers) { run ->
            run.route = RouteSource.Resolved(LOCALHOST_ADDRESS)
            run.monitor.names(VPNS.first())
            run.carriesOnFor(2.minutes)
            assertEquals(SocketTicket.FIRST, run.carried.ticket)
            assertFalse(
                run.pair.client.connection.edge.watch
                    .isBesideVpn(),
            )
        }

    /** A connection on Wi-Fi, by the platform's route, and a VPN's address beside it that the route leaves from once there is one. */
    private fun besideVpnRun(
        into: IntoVpn = IntoVpn.WhenBetter,
        body: suspend (StandbyRun) -> Unit,
    ) = standbyRun(STANDBY_OPTIONS.withStandbyLink(StandbyLink.DefaultLinkOnly), attached = false, into = into) { run ->
        run.monitor.linkAddresses.value =
            LinkAddresses.Reported(
                mapOf(STANDBY_WIFI to setOf(IpAddress(LOCALHOST_ADDRESS))) + VPNS.take(2).associateWith { setOf(IpAddress(VPN_ADDRESS)) },
            )
        run.pair.boundAt = { bind, port -> bind.withPort(port) }
        run.pair.runFor(3.seconds)
        run.route = RouteSource.Resolved(VPN_ADDRESS)
        body(run)
    }

    private fun StandbyRun.isInTheVpn(): Boolean = carried.local.withPort(0) == VPN_HOST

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
        const val VPN_ADDRESS = "127.0.0.2"

        fun hostOf(address: String) = SocketAddress(IpAddress(address), Port(1)).toPeerKey().withPort(0)

        val VPN_HOST = hostOf(VPN_ADDRESS)
        val WIFI_HOST = hostOf(LOCALHOST_ADDRESS)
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
