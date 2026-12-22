@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.io.testkit.datagram.run
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the network says about one peer (a refusal read, an address that changed) reaches the machine as news about that peer only. */
class DatagramPeerSignalsTests {
    private val memory = TestMemory()
    private val client = PeerKey.v4(5000, 0x0A000101u)
    private val server = PeerKey.v4(5001, 0x0A000102u)
    private val other = PeerKey.v4(5002, 0x0A000103u)
    private val rebound = PeerKey.v4(61000, 0xC0A80001u)

    @AfterTest
    fun giveBack() = memory.releaseAll()

    /** Sends one byte to each peer in [targets] once, records who it hears from and what it is told about peers. */
    private class Talker(
        private val local: PeerKey,
        private val targets: List<PeerKey>,
    ) : Recording() {
        private var sent = false
        val heardFrom = ArrayList<PeerKey>()

        override fun onDatagram(
            from: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            mark: Ecn,
            now: Nanos,
        ) {
            heardFrom += from
        }

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            if (!sent) {
                sent = true
                for (t in targets) {
                    out.buffer(local).writeByte(1)
                    check(out.cut(t) == Put.Taken)
                }
            }
            return DatagramWake.Idle
        }
    }

    /** Answers every datagram with one byte to where it came from. */
    private class Echo(
        private val local: PeerKey,
    ) : Recording() {
        private val pending = ArrayDeque<PeerKey>()
        val heardFrom = ArrayList<PeerKey>()

        override fun onDatagram(
            from: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            mark: Ecn,
            now: Nanos,
        ) {
            heardFrom += from
            pending.addLast(from)
        }

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            while (pending.isNotEmpty()) {
                out.buffer(local).writeByte(2)
                if (out.cut(pending.first()) == Put.Full) break
                pending.removeFirst()
            }
            return DatagramWake.Idle
        }
    }

    @Test
    fun aRefusalReadForOnePeerIsToldAsThatPeerAndOthersStillArriveOnTheSameLink() {
        val net = VirtualDatagramNet(memory)
        val talker = Talker(client, listOf(server))
        val echo = Echo(server)
        val link = net.link(client)
        val hostA = DatagramHost(talker, memory).also { it.add(client, link) }
        val hostB = DatagramHost(echo, memory).also { it.add(server, net.link(server)) }
        link.refusePeer(other) // a late or forged answer about a peer this machine may not even know
        net.run(listOf(hostA, hostB)) { false }
        assertEquals(listOf(other), talker.refusals.map { it.peer })
        assertEquals(DatagramRefusal.PeerRefusal.Unreachable.Port, talker.refusals.single().why)
        assertEquals(client, talker.refusals.single().on)
        assertTrue(talker.lost.isEmpty(), "a hint about one peer never closes the link")
        assertEquals(listOf(server), talker.heardFrom, "the other peer's reply still arrived after the refusal")
    }

    @Test
    fun aPeerWhoseAddressChangedArrivesFromTheNewAddressAndAnswersGoToIt() {
        val net = VirtualDatagramNet(memory)
        val talker = Talker(client, listOf(server))
        val echo = Echo(server)
        val hostA = DatagramHost(talker, memory).also { it.add(client, net.link(client)) }
        val hostB = DatagramHost(echo, memory).also { it.add(server, net.link(server)) }
        assertEquals(VirtualDatagramNet.Rebound.Done, net.rebind(client, appearsAs = rebound))
        net.run(listOf(hostA, hostB)) { false }
        assertEquals(listOf(rebound), echo.heardFrom, "the server sees the client from its new address")
        assertEquals(listOf(server), talker.heardFrom, "and the answer to that address reaches the client's link")
    }
}
