@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp.proof

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The proof that a protocol other than QUIC runs on a datagram link: STUN binding transactions and an ICE connectivity
 * check, written once as machines over [DatagramHost], run by one body over any [ProofNetwork]. The virtual net runs it
 * everywhere; real loopback runs the same methods on the JVM. Nothing in a body names which network it is on.
 */
internal abstract class StunIceContract {
    protected abstract fun network(): ProofNetwork

    protected val net: ProofNetwork by lazy { network() }
    private val factory = BufferFactory.Default
    private val hosts = mutableListOf<DatagramHost>()

    @AfterTest
    fun closeNetwork() {
        hosts.forEach { it.close(net.now) }
        net.close()
    }

    protected fun host(machine: com.ditchoom.io.datagram.DatagramMachine) = DatagramHost(machine, factory).also { hosts += it }

    @Test
    fun aBindingRequestIsAnsweredWithTheAddressTheServerSawAndTheClientLearnsItsOwn() {
        val server = net.endpoint(PeerKey.v4(3478, 0xC6336401L))
        val client = net.endpoint(PeerKey.v4(32853, 0xC0000201L))
        val serverMachine = StunServerMachine()
        val clientMachine = StunClientMachine(client.local, Random(7))
        val serverHost = host(serverMachine).also { it.add(server.local, server.link) }
        val clientHost = host(clientMachine).also { it.add(client.local, client.link) }
        clientMachine.bindingRequest(server.local)
        assertTrue(net.run(listOf(clientHost, serverHost)) { clientMachine.results.isNotEmpty() })
        val done = clientMachine.results.single() as StunResult.Done
        assertEquals(client.local, done.mapped, "the server reported the source it saw")
        assertEquals(server.local, done.server)
        assertEquals(1, serverMachine.served)
        assertEquals(1, clientMachine.sentAt.size, "an answered request is not sent again")
    }

    @Test
    fun severalTransactionsToTwoServersFromOneSocketEachFindTheirOwnAnswer() {
        val first = net.endpoint(PeerKey.v4(3478, 0xC6336401L))
        val second = net.endpoint(PeerKey.v4(3479, 0xC6336402L))
        val client = net.endpoint(PeerKey.v4(40000, 0xC0000201L))
        val firstMachine = StunServerMachine()
        val secondMachine = StunServerMachine()
        val clientMachine = StunClientMachine(client.local, Random(11))
        val hosts =
            listOf(
                host(clientMachine).also { it.add(client.local, client.link) },
                host(firstMachine).also { it.add(first.local, first.link) },
                host(secondMachine).also { it.add(second.local, second.link) },
            )
        clientMachine.bindingRequest(first.local)
        clientMachine.bindingRequest(second.local)
        clientMachine.bindingRequest(first.local)
        assertTrue(net.run(hosts) { clientMachine.results.size == 3 })
        assertEquals(
            listOf(first.local, first.local, second.local).sortedBy {
                it.port
            },
            clientMachine.results.map { (it as StunResult.Done).server }.sortedBy { it.port },
        )
        assertEquals(2, firstMachine.served)
        assertEquals(1, secondMachine.served)
    }

    @Test
    fun twoAgentsWithOneCandidateEachAgreeOnTheNominatedPair() = connect(localsPerSide = 1)

    @Test
    fun twoAgentsWithTwoCandidatesEachAgreeOnOnePairAndEveryDatagramNamesTheSocketItCameTo() = connect(localsPerSide = 2)

    private fun connect(localsPerSide: Int) {
        val aliceEnds = (0 until localsPerSide).map { net.endpoint(PeerKey.v4(4000 + it, 0x0A000101L + it)) }
        val bobEnds = (0 until localsPerSide).map { net.endpoint(PeerKey.v4(5000 + it, 0x0A000201L + it)) }
        val alice = IceMachine(true, aliceEnds.map { it.local }, bobEnds.map { it.local }, "aliceUf", "bobUf", Random(1))
        val bob = IceMachine(false, bobEnds.map { it.local }, aliceEnds.map { it.local }, "bobUf", "aliceUf", Random(2))
        val aliceHost = host(alice).also { h -> aliceEnds.forEach { h.add(it.local, it.link) } }
        val bobHost = host(bob).also { h -> bobEnds.forEach { h.add(it.local, it.link) } }
        assertTrue(net.run(listOf(aliceHost, bobHost)) { alice.isConnected && bob.isConnected }, "alice ${alice.pairs} bob ${bob.pairs}")
        val a = assertNotNull(alice.nominated)
        val b = assertNotNull(bob.nominated)
        assertEquals(a.local, b.remote, "alice's socket is bob's remote")
        assertEquals(a.remote, b.local, "bob's socket is alice's remote")
        // Every datagram alice heard arrived on one of her own sockets, from one of bob's.
        assertTrue(
            alice.heard.isNotEmpty() &&
                alice.heard.all { (on, from) -> on in aliceEnds.map { it.local } && from in bobEnds.map { it.local } },
        )
        assertTrue(bob.heard.all { (on, from) -> on in bobEnds.map { it.local } && from in aliceEnds.map { it.local } })
    }
}
