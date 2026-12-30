package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.IpAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A flood in one relay or connection leaves the others what is theirs. The proxy's own ledger and default limits, a second in steps of 1 ms. */
class FairSharesTests {
    private val clock = HeldClock()
    private val ledger = TunnelLedger(UdpTunnelLimits.Default)

    private fun connection() = TunnelRateGate(UdpTunnelLimits.Default.connection.rate)

    private fun enter(
        connection: TunnelRateGate,
        ways: Int = TunnelRates.WAYS_OF_A_TUNNEL,
        from: String = "203.0.113.1",
    ): TunnelLedger.Place =
        assertIs<TunnelLedger.Entry.Entered>(ledger.enter(TunnelClient.of(IpAddress(from)), connection, ways, clock.now().raw)).place

    private fun TunnelLedger.Place.rates() = TunnelRates(connection, ofClient, ofProxy, clock)

    private fun relay(connection: TunnelRateGate) =
        enter(connection, TunnelRates.WAYS_OF_A_RELAY).rates().OfRelay(UdpRelayLimits.Default.rate)

    /** What of a second got through: of [quiet], asked once in 10 ms, and of all [floods], asked 20 times a millisecond each. */
    private class Passed(
        val quiet: Int,
        val floods: Int,
    )

    private fun aSecond(
        floods: List<TunnelRates.OfRelay>,
        quiet: () -> RateAnswer,
    ): Passed {
        // The floods are well under way as the quiet one is looked at.
        repeat(200) { millisecondOf(floods) }
        var flooded = 0
        val went =
            (0 until 1_000).count { at ->
                flooded += millisecondOf(floods)
                at % 10 == 0 && quiet() == RateAnswer.Goes
            }
        return Passed(went, flooded)
    }

    private fun millisecondOf(floods: List<TunnelRates.OfRelay>): Int {
        clock.time += 1_000_000
        return floods.sumOf { flood -> (1..20).count { flood.arriving(100) == RateAnswer.Goes } }
    }

    /** Two relays may bring as much as their whole connection: a tunnel and a third relay beside them go on, both ways. */
    @Test
    fun twoFloodedRelaysLeaveTheirConnectionsOthersAlone() {
        val one = connection()
        val floods = List(2) { relay(one) }
        val tunnel = enter(one).rates()
        val relay = relay(one)
        val passed = aSecond(floods) { listOf(tunnel.ask(1_200), relay.arriving(1_200), relay.leaving(1_200)).maxOf { it } }
        assertEquals(100, passed.quiet)
        assertTrue(
            passed.floods in 9_000..10_100,
            "the floods had ${passed.floods} of what nobody else used, or more than the connection's",
        )
    }

    /** What strangers send to a relay leaves what its own client sends through it alone. */
    @Test
    fun aFloodedRelayStillTakesItsClientsAnswers() {
        val one = connection()
        val floods = List(2) { relay(one) }
        assertEquals(100, aSecond(floods) { floods.first().leaving(1_200) }.quiet)
    }

    /** Four connections may bring as much as everybody behind one address: a neighbour there goes on, whatever else its connection does. */
    @Test
    fun floodedConnectionsLeaveTheirNeighbourAlone() {
        val floods = List(4) { connection() }.flatMap { flooded -> List(2) { relay(flooded) } }
        val neighbour = enter(connection()).rates()
        val passed = aSecond(floods) { neighbour.ask(1_200) }
        assertEquals(100, passed.quiet)
        assertTrue(passed.floods in 19_000..20_100, "the floods had ${passed.floods}")
    }

    /** A connection has what its own quiet tunnels leave before the floods of other connections have it. */
    @Test
    fun whatAConnectionsTunnelsLeaveIsItsOwn() {
        val floods = List(4) { connection() }.flatMap { flooded -> List(2) { relay(flooded) } }
        val one = connection()
        val quiet = List(15) { enter(one) }
        val busy = enter(one).rates()
        val passed = aSecond(floods) { List(5) { busy.ask(100) }.maxOf { it } }
        assertEquals(100, passed.quiet, "beside ${quiet.size} quiet tunnels")
    }

    /** Nobody gets more by going and coming back: a new part of a rate starts empty. */
    @Test
    fun openingAgainBringsNothing() {
        val one = connection()
        var went = 0
        repeat(40) {
            val place = enter(one)
            val rates = place.rates()
            went += (1..1_000).count { rates.ask(100) == RateAnswer.Goes }
            ledger.leave(place, clock.now().raw)
        }
        assertEquals(1_000, went, "a tenth of a second's of its connection")
    }

    /** Who left is counted no more: the rate is again all of those who stay. */
    @Test
    fun aRateIsEvenAmongThoseWhoAreThere() {
        val one = connection()
        val stays = enter(one)
        val leave = List(5) { enter(one) } + enter(connection(), from = "203.0.113.9")
        assertEquals(listOf(6L, 1L, 2L), listOf(one.sharers, stays.ofClient.all.sharers, stays.ofProxy.all.sharers))
        leave.forEach { ledger.leave(it, clock.now().raw) }
        assertEquals(listOf(1L, 1L, 1L), listOf(one.sharers, stays.ofClient.all.sharers, stays.ofProxy.all.sharers))
    }
}
