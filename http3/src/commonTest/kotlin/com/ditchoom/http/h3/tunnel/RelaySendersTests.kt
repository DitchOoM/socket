@file:OptIn(ExperimentalSansIoApi::class, EngineApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.h3.server.RelaySender
import com.ditchoom.http.h3.server.RelaySocket
import com.ditchoom.http.h3.server.RelayVerdict
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.testkit.orders.Effort
import com.ditchoom.sansio.testkit.orders.OrderBroken
import com.ditchoom.sansio.testkit.orders.OrdersRun
import com.ditchoom.sansio.testkit.orders.everyOrder
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The memory of who wrote to a relay's door, in every order that knocks, sends of the client, silence and the sweep can come in: an attacker
 * who holds the login chooses the order. What went out is held against a ledger of its own, which knows nothing of the memory.
 */
class RelaySendersTests {
    /** What one address is owed, by the rule as it is written down and not as it is built. */
    private class Owed {
        var wrote = 0L
        var got = 0L
        var lastWrote = NEVER

        /** It wrote after something was sent to it. */
        var answered = false

        fun writes(
            octets: Long,
            now: Long,
        ) {
            // Whoever was silent too long begins anew.
            if (lastWrote == NEVER || now - lastWrote >= SILENCE) {
                wrote = 0
                got = 0
                answered = false
            }
            if (got > 0) answered = true
            wrote += octets
            lastWrote = now
        }
    }

    /** Two addresses at a door that remembers one or both, and a client that sends to each. [strays] sends where nobody wrote. */
    private fun orders(
        senders: Int,
        strays: Boolean = false,
    ): OrdersRun =
        everyOrder(Effort.Default.withRuns(400_000)) {
            val door = SteppedDoor()
            val limits = UdpRelayLimits.Default.withSenders(senders)
            val socket = RelaySocket(door, limits, 0, { RelayVerdict.Allowed }, clock, BufferFactory.managed())
            val owed = mapOf(BEN to Owed(), CARL to Owed())
            var broken = ""
            val listener = DeafListener()
            door.onSend = { to, octets ->
                val one = owed.getValue(to)
                one.got += onTheWire(to, octets)
                val now = clock.now().raw
                if (one.lastWrote == NEVER) broken = "$to never wrote"
                if (now - one.lastWrote >= SILENCE) broken = "$to was silent"
                if (!one.answered && one.got > 3 * one.wrote) broken = "$to got ${one.got} for ${one.wrote}"
            }

            fun find(address: SocketAddress): List<RelaySender> {
                val key = RelayPeer.keyOf(address)
                return socket.find(key.hi, RelayPeer.mappedLo(key), key.port, { listOf(it) }, { emptyList() })
            }

            for ((name, address, times) in listOf(Triple("ben", BEN, 2), Triple("carl", CARL, 1))) {
                var knocks = 0
                var sends = 0
                repeat(times) { n ->
                    // The second of two that are alike comes after the first.
                    may("$name knocks $n", whenever = { knocks == n }) {
                        knocks++
                        owed.getValue(address).writes(onTheWire(address, OCTETS), clock.now().raw)
                        door.knock(socket, listener, address, OCTETS)
                    }
                    may("the client sends $name $n", whenever = { sends == n }) {
                        sends++
                        if (strays) {
                            door.send(
                                address,
                                words(OCTETS),
                            )
                        } else {
                            find(address).forEach { socket.send(it, words(2 * OCTETS)).let { } }
                        }
                    }
                }
            }
            may("two minutes pass") { clock.advance(SILENCE) }
            may("the sweep comes") { socket.forgetSilent(clock.now().raw, listener) }
            always("nobody gets what the rule does not owe") { broken.isEmpty() }
            always("no more are remembered than may be") { socket.size <= senders }
        }

    private fun everyOrderWith(senders: Int) {
        val run = orders(senders)
        println("[relay senders, $senders remembered] $run")
        run.assertComplete()
    }

    // Two tests: each is 28,395 orders, and a test's time limit is for one of them.
    @Test
    fun nobodyGetsMoreThanTheRuleOwesThemWithOneRemembered() = everyOrderWith(senders = 1)

    @Test
    fun nobodyGetsMoreThanTheRuleOwesThemWithBothRemembered() = everyOrderWith(senders = 2)

    /** The control: a relay that sends where it is told breaks the ledger at once. */
    @Test
    fun aRelayWithoutTheMemoryWouldBeSeen() {
        assertFailsWith<OrderBroken> { orders(2, strays = true) }.let { }
    }

    private companion object {
        const val NEVER = Long.MIN_VALUE / 2
        const val OCTETS = 100

        /** With the headers of IPv4 or IPv6, and UDP's. */
        fun onTheWire(
            address: SocketAddress,
            octets: Int,
        ): Long = octets + if (address == CARL) 48L else 28L

        val SILENCE = UdpRelayLimits.Default.senderSilence.inWholeNanoseconds
    }
}
