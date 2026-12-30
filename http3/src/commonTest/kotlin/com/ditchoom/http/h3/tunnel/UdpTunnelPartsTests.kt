@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.IpAddress
import com.ditchoom.buffer.bytes
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What a proxy's tunnels share on a connection: the rate, and the places. */
class UdpTunnelPartsTests {
    /** A clock a test holds. */
    private class Held : Clock {
        var at = 5_000_000_000L

        override fun now(): Nanos = Nanos(at)

        override suspend fun sleepUntil(time: Nanos) = error("nothing here waits")
    }

    private val clock = Held()

    private fun gate(
        datagrams: Int,
        octets: Int,
    ) = TunnelRateGate(UdpTunnelRate.PerSecond.of(datagrams, octets.bytes))

    private fun TunnelRateGate.goes(
        times: Int,
        octets: Int,
    ): Int = (1..times).count { ask(octets, clock.at) == RateAnswer.Goes }

    @Test
    fun aTenthOfASecondsGoAtOnceAndThenTheRate() {
        val gate = gate(100, 1_000_000)
        assertEquals(10, gate.goes(50, 1))
        clock.at += 10_000_000
        assertEquals(1, gate.goes(50, 1), "ten milliseconds later one more")
        var passed = 0
        repeat(1_000) {
            clock.at += 1_000_000
            passed += gate.goes(3, 1)
        }
        assertTrue(passed in 99..101, "$passed in a second of 100")
    }

    @Test
    fun octetsAreBoundedToo() {
        val gate = gate(1_000_000, 10_000)
        assertEquals(1, gate.goes(5, 1_000), "a tenth of a second's 10,000")
        clock.at += 100_000_000
        assertEquals(1, gate.goes(5, 1_000))
    }

    /** A rate below one datagram's size slows it down and does not stop it. */
    @Test
    fun aDatagramLargerThanTheBurstGoesWhenTheBucketIsFull() {
        val gate = gate(1_000, 500)
        assertEquals(1, gate.goes(3, 1_000))
        clock.at += 1_900_000_000
        assertEquals(0, gate.goes(3, 1_000))
        clock.at += 200_000_000
        assertEquals(1, gate.goes(3, 1_000))
    }

    @Test
    fun unlimitedIsUnlimited() {
        assertEquals(10_000, TunnelRateGate(UdpTunnelRate.Unlimited).goes(10_000, 65_000))
    }

    private fun client(text: String) = TunnelClient.of(IpAddress(text))

    private fun TunnelLedger.taken(client: TunnelClient): TunnelLedger.Place =
        assertIs<TunnelLedger.Entry.Entered>(
            enter(client, TunnelRateGate(UdpTunnelRate.Unlimited), TunnelRates.WAYS_OF_A_TUNNEL, clock.at),
        ).place

    private fun TunnelLedger.full(client: TunnelClient): UdpTunnelHolder =
        assertIs<TunnelLedger.Entry.Full>(
            enter(client, TunnelRateGate(UdpTunnelRate.Unlimited), TunnelRates.WAYS_OF_A_TUNNEL, clock.at),
        ).whose

    private fun ledger(
        client: Int,
        proxy: Int,
    ) = TunnelLedger(
        UdpTunnelLimits.Default
            .withClient(UdpTunnelShare(client, UdpTunnelRate.PerSecond.of(100, 1_000_000.bytes)))
            .withProxy(UdpTunnelShare(proxy, UdpTunnelRate.Unlimited)),
    )

    @Test
    fun aClientIsAnIpv4AddressHoweverItIsWrittenOrASlash64() {
        assertEquals(client("203.0.113.7"), client("::ffff:203.0.113.7"))
        assertEquals(client("2001:db8:1:2::1"), client("2001:db8:1:2:ffff::9"))
        assertTrue(client("2001:db8:1:2::1") != client("2001:db8:1:3::1"))
        assertTrue(client("203.0.113.7") != client("203.0.113.8"))
    }

    @Test
    fun theProxyHasALimitOverAllItsClients() {
        val ledger = ledger(client = 2, proxy = 3)
        val first = ledger.taken(client("203.0.113.1"))
        ledger.taken(client("203.0.113.1"))
        assertEquals(UdpTunnelHolder.Client, ledger.full(client("203.0.113.1")))
        ledger.taken(client("203.0.113.2"))
        assertEquals(UdpTunnelHolder.Proxy, ledger.full(client("203.0.113.3")))
        clock.at += 2_000_000_000
        ledger.leave(first, clock.at)
        ledger.taken(client("203.0.113.3"))
    }

    /** What is kept of a client goes with its last tunnel, when a second has passed since it was opened. */
    @Test
    fun aClientThatLeftLeavesNothing() {
        val ledger = ledger(client = 2, proxy = 1_000)
        val places = (1..200).map { ledger.taken(client("203.0.113.$it")) }
        assertEquals(200, ledger.clients)
        clock.at += 999_999_999
        places.take(100).forEach { ledger.leave(it, clock.at) }
        assertEquals(200, ledger.clients, "held for the rest of the second")
        clock.at += 1
        places.drop(100).forEach { ledger.leave(it, clock.at) }
        assertEquals(0, ledger.clients)
    }

    /** The connections of a client share its rate, and nobody else's. */
    @Test
    fun aClientsConnectionsShareItsRate() {
        val ledger = ledger(client = 9, proxy = 9)

        fun rates(place: TunnelLedger.Place) = TunnelRates(place.connection, place.ofClient, place.ofProxy, clock)
        val one = rates(ledger.taken(client("203.0.113.1")))
        val two = rates(ledger.taken(client("203.0.113.1")))
        val other = rates(ledger.taken(client("203.0.113.2")))
        assertEquals(10, (1..50).count { (if (it % 2 == 0) one else two).ask(1) == RateAnswer.Goes })
        assertEquals(10, (1..50).count { other.ask(1) == RateAnswer.Goes })
    }

    @Test
    fun theDoorClosesOnceAndWaitsForTheLastToLeave() =
        recordedTest {
            val tunnels = UdpTunnels()
            val first = assertIs<TunnelEntry.Entered>(tunnels.enter(2)).place
            val second = assertIs<TunnelEntry.Entered>(tunnels.enter(2)).place
            assertEquals(TunnelEntry.Full, tunnels.enter(2))
            val ending = async { tunnels.endAll() }
            val again = async { tunnels.endAll() }
            runCurrent()
            assertEquals(TunnelEntry.Closing, tunnels.enter(9))
            tunnels.leave(first)
            runCurrent()
            assertTrue(!ending.isCompleted && !again.isCompleted)
            tunnels.leave(second)
            tunnels.leave(second)
            runCurrent()
            assertTrue(ending.isCompleted && again.isCompleted)
            assertEquals(0, tunnels.size)
            tunnels.endAll()
        }
}
