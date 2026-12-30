@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.buffer.bytes
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.test.Test
import kotlin.test.assertEquals

/** The rates of one that shares [client] and [proxy] with others. */
internal fun ratesOf(
    connection: TunnelRateGate,
    client: TunnelRateGate,
    proxy: TunnelRateGate,
    clock: Clock,
): TunnelRates {
    val now = clock.now().raw
    return TunnelRates(connection, SharedRate(client, RateShare.from(now)), SharedRate(proxy, RateShare.from(now)), clock)
}

/** How fast a relay goes, and what it leaves of the rates it shares. A tenth of a second's may come at once, and the clock stands still. */
class RelayRatesTests {
    private val clock = HeldClock()

    private fun gate(perSecond: Int) = TunnelRateGate(UdpTunnelRate.PerSecond.of(perSecond, Int.MAX_VALUE.bytes))

    private val free = TunnelRateGate(UdpTunnelRate.Unlimited)

    /** How many of [asks] go now. */
    private fun go(
        asks: Int = 1_000,
        ask: () -> RateAnswer,
    ): Int = List(asks) { ask() }.count { it == RateAnswer.Goes }

    /** The default: 20 Mbit a second are 250,000 octets in a tenth of one, and 5,000 datagrams are 500. */
    @Test
    fun aRelayGoesAtTwentyMbitEachWayUnlessTheAppSaysOtherwise() {
        fun relay(limits: UdpRelayLimits) = ratesOf(free, free, free, clock).OfRelay(limits.rate)
        val usual = relay(UdpRelayLimits.Default)
        assertEquals(250, go { usual.leaving(1_000) })
        assertEquals(250, go { usual.arriving(1_000) }, "the other way has a rate of its own")
        clock.time += 1_000_000_000
        assertEquals(500, go { usual.arriving(1) })
        val faster = relay(UdpRelayLimits.Default.withRate(UdpTunnelRate.PerSecond.of(8_000, 5_000_000.bytes)))
        assertEquals(500, go { faster.leaving(1_000) })
        assertEquals(1_000, go { relay(UdpRelayLimits.Default.withRate(UdpTunnelRate.Unlimited)).leaving(60_000) })
    }

    /** Ten relays of ten clients, each flooded by strangers: another client's tunnel and relay go on as if nothing were. */
    @Test
    fun whatStrangersSendUsesUpNothingOfOtherClients() {
        val proxy = gate(20)
        repeat(10) {
            val flooded = ratesOf(free, free, proxy, clock).OfRelay(UdpTunnelRate.Unlimited)
            assertEquals(1_000, go { flooded.arriving(1) })
        }
        val other = ratesOf(free, free, proxy, clock)
        assertEquals(1, go(1) { other.ask(1) })
        assertEquals(1, go { other.OfRelay(UdpTunnelRate.Unlimited).leaving(1) }, "of the two the proxy lets go at once")
    }

    /** What arrives is still the client's own: its relays bring it no more than its tunnels may. */
    @Test
    fun whatArrivesCountsAgainstItsConnectionAndItsClient() {
        for (rates in listOf(ratesOf(gate(20), free, free, clock), ratesOf(free, gate(20), free, clock))) {
            assertEquals(2, go { rates.OfRelay(UdpTunnelRate.Unlimited).arriving(1) })
            assertEquals(0, go { rates.ask(1) })
        }
    }

    /** What a relay has over its own rate takes nothing from the client's others. */
    @Test
    fun aFloodedRelayLeavesTheClientItsOthers() {
        val rates = ratesOf(gate(100), free, free, clock)
        val relay = rates.OfRelay(UdpTunnelRate.PerSecond.of(20, Int.MAX_VALUE.bytes))
        assertEquals(2, go { relay.arriving(1) })
        assertEquals(2, go { relay.leaving(1) })
        assertEquals(6, go { rates.ask(1) })
    }
}
