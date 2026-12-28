package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.quic.quiche.core.testing.peerKeyOf
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * Gap 9: one connection, a phone that starts on an IPv4 Wi-Fi, takes an IPv6 network, goes to a network of IPv4 only and comes back
 * to IPv6. Each network gives the next socket its address, as the interface of that network does; every move lands and the echo is
 * whole after each. What this pair cannot show: the server is one IPv4 address for the whole run, so a peer that was reached
 * over IPv6 and is not reachable from an IPv4-only network is not constructed here.
 */
class ScenarioIpFamilyVirtualTests {
    @Test
    fun aConnectionMovesFromIpv4ToIpv6ToIpv4AndBackWithEveryEchoWhole() =
        VirtualPair.with(scenarioOptions) { pair ->
            serveEchoes(pair)
            val moves = LandedMoves(this, pair)
            val families = ArrayList<PeerFamily>()
            families += pair.clientAddress().family
            for ((n, host) in listOf(V6_WIFI, V4_CELLULAR, V6_WIFI_AGAIN).withIndex()) {
                pair.moveHosts.addLast(peerKeyOf(host, 0))
                pair.moveNow()
                pair.runUntil(within = 10.seconds) { moves.count >= n + 1 }
                families += pair.clientAddress().family
                var echoed = 0
                launch { echoed = pair.requestOnce(ECHO) }
                pair.runUntil(within = 10.seconds) { echoed > 0 }
                assertEquals(ECHO, echoed, "echo after move ${n + 1} to $host")
            }
            moves.stop()
            assertEquals(listOf(PeerFamily.V4, PeerFamily.V6, PeerFamily.V4, PeerFamily.V6), families)
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    private companion object {
        const val ECHO = 600
        const val V6_WIFI = "2001:db8::9"
        const val V4_CELLULAR = "127.0.0.5"
        const val V6_WIFI_AGAIN = "2001:db8::a"
    }
}
