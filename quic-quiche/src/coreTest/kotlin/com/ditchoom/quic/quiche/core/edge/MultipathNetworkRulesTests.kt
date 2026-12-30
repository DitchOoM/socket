@file:OptIn(ExperimentalMultipathApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.InterfaceKind
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.ExperimentalMultipathApi
import com.ditchoom.quic.QuicMultipath
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.transport.network.IntoVpn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The second path of a client that holds two (RFC 10069) goes where any other route of the connection may go, and nowhere else: not beside a
 * VPN without the app's word, and not on a network the app left out. Real core and feed, virtual time.
 */
class MultipathNetworkRulesTests {
    @Test
    fun noPathIsOpenedBesideAVpn() =
        standbyRun(BOTH, delivery = Delivery.ToAddress, attached = false) { run ->
            run.monitor.names(VPN)
            run.pair.runFor(1.seconds)
            run.standby.attach()
            run.pair.runFor(1.minutes)
            assertEquals(0, run.pinned, "a path was opened beside the VPN")
            assertEquals(0, run.sentOnMobile())
        }

    /** The path is there before the VPN: it is let go with its socket, sends nothing from then on, and is opened again once the VPN is gone. */
    @Test
    fun aVpnThatComesUpEndsTheKeptPath() =
        standbyRun(BOTH, delivery = Delivery.ToAddress) { run ->
            run.pair.runFor(3.seconds)
            assertEquals(2, run.pair.clientSockets)
            val sent = run.sentOnMobile()
            assertTrue(sent > 0)
            run.monitor.names(VPN)
            run.pair.runFor(1.minutes)
            assertEquals(1, run.pair.secondsClosed, "the socket on mobile is still open")
            assertEquals(sent, run.sentOnMobile(), "something left beside the VPN")
            assertEquals(1, run.standby.releases)
            run.monitor.names(STANDBY_WIFI)
            run.pair.runFor(3.seconds)
            assertEquals(2, run.pinned, "no path is ready after the VPN")
            run.onStandby()
        }

    /** Wi-Fi carries, mobile is ready: the VPN takes the ready path away, and what runs on Wi-Fi goes on there without a pause. */
    @Test
    fun aVpnThatComesUpLeavesThePathThatCarriesWhereItIs() =
        standbyRun(BOTH, delivery = Delivery.ToAddress) { run ->
            run.pair.runFor(3.seconds)
            assertEquals(2, run.pair.clientSockets)
            run.pair.defaultSlower = 20.milliseconds
            run.monitor.names(VPN)
            run.carriesOnFor(1.minutes)
            assertEquals(SocketTicket.FIRST, run.carried.ticket, "the path that carries was left")
            assertEquals(1, run.standby.releases, "mobile is still held ready beside the VPN")
        }

    /** The VPN comes up while mobile carries. With the app's word the connection goes into it, and mobile is not kept as the second path. */
    @Test
    fun aVpnThatComesUpWhileMobileCarriesKeepsNoPathThere() =
        standbyRun(BOTH, delivery = Delivery.ToAddress, into = IntoVpn.OnceItAnswers) { run ->
            run.pair.runFor(3.seconds)
            run.onStandby()
            run.pair.defaultDark = false
            run.monitor.names(VPN)
            run.pair.runFor(5.seconds)
            val sent = run.sentOnMobile()
            run.pair.runFor(1.minutes)
            assertIs<SocketPin.Default>(run.carried.pin, "it stayed outside the VPN")
            assertEquals(sent, run.sentOnMobile(), "something left beside the VPN")
            assertEquals(1, run.standby.releases)
        }

    /** Without it mobile, which carries and answers, goes on: only the path that does not carry is taken from it. */
    @Test
    fun mobileThatCarriesGoesOnBesideAVpnThatIsNoBetter() =
        standbyRun(BOTH, delivery = Delivery.ToAddress) { run ->
            run.pair.runFor(3.seconds)
            run.onStandby()
            run.pair.defaultDark = false
            run.pair.defaultSlower = 20.milliseconds
            run.monitor.names(VPN)
            run.carriesOnFor(1.minutes)
            assertIs<SocketPin.Network>(run.carried.pin, "it left a path that answers for one that is no better")
            assertEquals(0, run.standby.releases)
        }

    @Test
    fun withTheAppsWordThePathIsOpenedBesideAVpn() =
        standbyRun(BOTH, delivery = Delivery.ToAddress, around = AroundVpn.Allowed, attached = false) { run ->
            run.monitor.names(VPN)
            run.pair.runFor(1.seconds)
            run.standby.attach()
            run.pair.runFor(3.seconds)
            assertEquals(1, run.pinned)
            assertEquals(2, run.pair.clientSockets)
        }

    /** Mobile is left out: it is not opened ahead, and a silence is sat out. */
    @Test
    fun noPathIsOpenedOnANetworkTheAppLeftOut() =
        standbyRun(BOTH, delivery = Delivery.ToAddress, networks = AllowedNetworks.only(InterfaceKind.Wifi)) { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runFor(20.seconds)
            assertEquals(0, run.pinned, "a path was opened on mobile")
            assertEquals(0, run.sentOnMobile())
            val before = run.answers
            run.pair.defaultDark = false
            run.pair.runUntil(within = 20.seconds) { run.answers > before }
        }

    /** The bytes the client sent from mobile's address. */
    private fun StandbyRun.sentOnMobile(): Int = pair.receivedAtServer.filter { it.address.lo == pair.pinnedHost.lo }.sumOf { it.size }

    private companion object {
        val BOTH = STANDBY_OPTIONS.withMultipath(QuicMultipath.OneSpare)
        val VPN = NetworkId.Link(NetworkKind.Vpn(setOf(NetworkKind.Wifi)), 7L)
    }
}
