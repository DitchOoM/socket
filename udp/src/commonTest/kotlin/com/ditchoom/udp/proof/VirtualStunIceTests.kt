@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp.proof

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The shared body over the virtual net, plus what only a net that can lose, delay and hold time still can show. */
internal class VirtualStunIceTests : StunIceContract() {
    private var latencyMillis = 0L

    override fun network(): ProofNetwork = VirtualProofNetwork(latencyMillis)

    private val virtual get() = net as VirtualProofNetwork

    private val server = PeerKey.v4(3478, 0xC6336401L)
    private val client = PeerKey.v4(32853, 0xC0000201L)

    private fun stun(
        drop: (Int) -> Boolean = { false },
        extra: (StunClientMachine) -> Unit = {},
    ): Pair<StunClientMachine, StunServerMachine> {
        virtual.net.dropRule =
            com.ditchoom.io.testkit.datagram.VirtualDatagramNet
                .DropRule { _, _, i -> drop(i) }
        val s = net.endpoint(server)
        val c = net.endpoint(client)
        val clientMachine = StunClientMachine(c.local, Random(7))
        val serverMachine = StunServerMachine()
        val hosts =
            listOf(
                host(clientMachine).also { it.add(c.local, c.link) },
                host(serverMachine).also { it.add(s.local, s.link) },
            )
        extra(clientMachine)
        clientMachine.bindingRequest(server)
        net.run(hosts) { clientMachine.results.isNotEmpty() }
        return clientMachine to serverMachine
    }

    @Test
    fun aLostRequestIsSentAgainOnTheClockAtTheRtoDoubling() {
        val (c, _) = stun(drop = { it < 2 })
        assertEquals(listOf(0L, 500 * MS, 1500 * MS), c.sentAt)
        val done = c.results.single() as StunResult.Done
        assertEquals(1500 * MS, done.at.raw)
        assertEquals(client, done.mapped)
    }

    @Test
    fun aRequestNeverAnsweredFailsAfterRcRequestsAndTheFinalRmWait() {
        val (c, _) = stun(drop = { true })
        assertEquals(listOf(0L, 500, 1500, 3500, 7500, 15500, 31500).map { it * MS }, c.sentAt)
        assertEquals(39_500 * MS, (c.results.single() as StunResult.TimedOut).at.raw)
    }

    @Test
    fun aPeerThatIsNotThereRefusesItsRecordAndTheOtherServerStillAnswers() {
        val s = net.endpoint(server)
        val c = net.endpoint(client)
        val clientMachine = StunClientMachine(c.local, Random(3))
        val hosts =
            listOf(
                host(clientMachine).also { it.add(c.local, c.link) },
                host(StunServerMachine()).also { it.add(s.local, s.link) },
            )
        val dead = PeerKey.v4(3478, 0xC6336499L)
        clientMachine.bindingRequest(dead)
        clientMachine.bindingRequest(server)
        assertTrue(net.run(hosts) { clientMachine.results.size == 2 })
        val refused = clientMachine.results.filterIsInstance<StunResult.Refused>().single()
        assertEquals(dead, refused.server)
        assertTrue(refused.why is DatagramRefusal.PeerRefusal.Unreachable)
        assertEquals(
            server,
            clientMachine.results
                .filterIsInstance<StunResult.Done>()
                .single()
                .server,
        )
    }

    @Test
    fun iceConnectsThroughTheLossOfTheFirstSixDatagramsAndAcrossFortyMillisecondsOfLatency() {
        latencyMillis = 40
        virtual.net.dropRule =
            com.ditchoom.io.testkit.datagram.VirtualDatagramNet
                .DropRule { _, _, i -> i < 6 }
        val aliceEnd = net.endpoint(PeerKey.v4(4000, 0x0A000101L))
        val bobEnd = net.endpoint(PeerKey.v4(5000, 0x0A000201L))
        val alice = IceMachine(true, listOf(aliceEnd.local), listOf(bobEnd.local), "a", "b", Random(1))
        val bob = IceMachine(false, listOf(bobEnd.local), listOf(aliceEnd.local), "b", "a", Random(2))
        val hosts =
            listOf(
                host(alice).also { it.add(aliceEnd.local, aliceEnd.link) },
                host(bob).also { it.add(bobEnd.local, bobEnd.link) },
            )
        assertTrue(net.run(hosts) { alice.isConnected && bob.isConnected })
        assertTrue(net.now.raw > 0, "the lost checks were retransmitted on the clock")
    }

    @Test
    fun theFirstPairIsBlackholedSoTheSecondSocketCarriesAndNoCheckIsHeardOnTheFirst() {
        val a1 = net.endpoint(PeerKey.v4(4000, 0x0A000101L))
        val a2 = net.endpoint(PeerKey.v4(4001, 0x0A000102L))
        val b1 = net.endpoint(PeerKey.v4(5000, 0x0A000201L))
        val b2 = net.endpoint(PeerKey.v4(5001, 0x0A000202L))
        val blocked = setOf(a1.local, b1.local)
        virtual.net.dropRule =
            com.ditchoom.io.testkit.datagram.VirtualDatagramNet
                .DropRule { f, t, _ -> f in blocked && t in blocked }
        val alice = IceMachine(true, listOf(a1.local, a2.local), listOf(b1.local, b2.local), "a", "b", Random(1))
        val bob = IceMachine(false, listOf(b1.local, b2.local), listOf(a1.local, a2.local), "b", "a", Random(2))
        val hosts =
            listOf(
                host(alice).also { h -> listOf(a1, a2).forEach { h.add(it.local, it.link) } },
                host(bob).also { h -> listOf(b1, b2).forEach { h.add(it.local, it.link) } },
            )
        assertTrue(net.run(hosts) { alice.isConnected && bob.isConnected })
        val pair = alice.nominated!!
        assertTrue(!(pair.local == a1.local && pair.remote == b1.local), "nominated the blackholed pair")
        assertTrue(alice.heard.none { it.first == a1.local && it.second == b1.local })
    }
}
