package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.IpAddress
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.asLinkAddress
import com.ditchoom.quic.quiche.core.testing.pathKeyOf
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a connect may say of the network its socket is on, from what the platform said before the socket was opened and after. */
class OpenedOnTests {
    @Test
    fun aNetworkNamedBeforeAndAfterIsTheSocketsAndOneNamedOnceIsAGuess() {
        assertEquals(WIFI, on(says(WIFI), says(WIFI)))
        assertEquals(NetworkId.Unidentified, on(says(WIFI), says(CELL)), "it changed while the socket was opened")
        assertEquals(NetworkId.Unidentified, on(NOTHING_YET, says(WIFI)), "none was named before")
        assertEquals(NetworkId.Unidentified, on(says(WIFI), NOTHING_YET), "none is named now")
        assertEquals(NetworkId.Unidentified, on(NOTHING_YET, NOTHING_YET))
    }

    /** Away and back while the socket was opened: the socket may be on the network between. */
    @Test
    fun aNameThatStandsAgainAfterThePlatformSpokeIsAGuess() {
        assertEquals(NetworkId.Unidentified, on(says(WIFI), says(WIFI), spokeBetween = 2))
        assertEquals(WIFI, on(says(WIFI, WIFI to HERE), says(WIFI, WIFI to HERE), spokeBetween = 2), "its address says so")
    }

    @Test
    fun aVpnWhoseTransportsAreFilledInWhileTheSocketIsOpenedIsTheSameNetwork() = assertEquals(FULL_VPN, on(says(BARE_VPN), says(FULL_VPN)))

    @Test
    fun theOneNetworkThatHasTheSocketsAddressIsTheSocketsWhateverIsNamed() {
        assertEquals(CELL, on(says(WIFI, WIFI to THERE), says(WIFI, WIFI to THERE, CELL to HERE)), "the route moved before the name")
        assertEquals(CELL, on(says(WIFI, WIFI to THERE), says(CELL, CELL to HERE)))
        assertEquals(
            NetworkId.Unidentified,
            on(says(WIFI, WIFI to HERE), says(CELL, CELL to HERE)),
            "both had it, one before the socket was opened and one after",
        )
    }

    @Test
    fun anAddressOnTwoNetworksIsTheNamedOnesOnlyIfTheNameStood() {
        val both = arrayOf(WIFI to HERE, CELL to HERE)
        assertEquals(WIFI, on(says(WIFI, *both), says(WIFI, *both)))
        assertEquals(NetworkId.Unidentified, on(says(WIFI, *both), says(CELL, *both)))
    }

    /** The names of the networks are nothing to a socket whose peer is this host. */
    @Test
    fun aSocketToThisHostIsOnNoNetworkWhateverIsNamed() =
        assertEquals(NetworkId.Unidentified, on(says(WIFI, WIFI to HERE), says(WIFI, WIFI to HERE), reach = PeerReach.ThisHost))

    @Test
    fun aLoopbackAddressIsThisHostInEverySpellingAndNoOtherIs() {
        for (host in listOf(
            "127.0.0.1",
            "127.8.9.10",
            "::1",
            "::ffff:127.0.0.1",
        )) {
            assertEquals(PeerReach.ThisHost, reachOf(pathKeyOf(host, 443)), host)
        }
        for (host in listOf("192.0.2.1", "128.0.0.1", "::2", "2001:db8::1", "fe80::1", "::ffff:192.0.2.1")) {
            assertEquals(PeerReach.OverANetwork, reachOf(pathKeyOf(host, 443)), host)
        }
    }

    private fun on(
        before: MonitorReading,
        after: MonitorReading,
        spokeBetween: Long = 0L,
        reach: PeerReach = PeerReach.OverANetwork,
    ): NetworkId =
        openedOn(reach, FirstPin.Default, Heard(before, 3L), Heard(after, 3L + spokeBetween), pathKeyOf(HERE, 50_000)).networkOrNone()

    private companion object {
        const val HERE = "192.0.2.10"
        const val THERE = "192.0.2.77"
        val WIFI = NetworkId.Link(NetworkKind.Wifi, 1L)
        val CELL = NetworkId.Link(NetworkKind.Cellular, 2L)
        val BARE_VPN = NetworkId.Link(NetworkKind.Vpn(emptySet()), 9L)
        val FULL_VPN = NetworkId.Link(NetworkKind.Vpn(setOf(NetworkKind.Wifi)), 9L)
        val NOTHING_YET = MonitorReading(NetworkState.Unknown, LinkAddresses.NotReported)

        fun says(
            named: NetworkId,
            vararg links: Pair<NetworkId, String>,
        ) = MonitorReading(
            NetworkState.Routable(named, InternetAccess.Observed.Confirmed),
            if (links.isEmpty()) {
                LinkAddresses.NotReported
            } else {
                LinkAddresses.Reported(links.associate { (id, host) -> id to setOf(IpAddress(host).asLinkAddress()) })
            },
        )
    }
}
