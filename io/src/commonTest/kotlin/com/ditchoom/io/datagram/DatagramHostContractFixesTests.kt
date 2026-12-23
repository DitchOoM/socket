@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.bytes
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

/** Each test names the host defect it was written red for. */
class DatagramHostContractFixesTests {
    private val memory = TestMemory()
    private val a = PeerKey.v4(5000, 0x0A000101u)
    private val b = PeerKey.v4(5001, 0x0A000102u)

    @AfterTest
    fun giveBack() = memory.releaseAll()

    /** Owes [total] one-byte datagrams to [peer]; writes until the outbox is full, then says nothing is due. */
    private class Owes(
        private val local: PeerKey,
        private val peer: PeerKey,
        private val total: Int,
    ) : Recording() {
        var sent = 0
            private set

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            while (sent < total) {
                val room = out.buffer(local)
                if (room.remaining() == 0) break
                room.writeByte(sent.toByte())
                if (out.cut(peer) == Put.Full) break
                sent++
            }
            return DatagramWake.Idle
        }
    }

    private class Counts : Recording() {
        var arrived = 0

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) {
            arrived++
        }

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake = DatagramWake.Idle
    }

    /** A9: a machine that owes more than the outbox holds is flushed again as the sends make room, with no other wake. */
    @Test
    fun aMachineOwingMoreThanTheOutboxHoldsIsFlushedAgainAsRoomAppears() {
        val net = VirtualDatagramNet(memory)
        val owes = Owes(a, b, 200)
        val counts = Counts()
        val hostA =
            DatagramHost(
                owes,
                memory,
                HostOptions.Default.withSlots(DatagramSlots.of(8, 1500.bytes)),
            ).also { it.add(a, net.link(a)) }
        val hostB =
            DatagramHost(
                counts,
                memory,
                HostOptions.Default.withSlots(DatagramSlots.of(64, 1500.bytes)),
            ).also { it.add(b, net.link(b)) }
        net.run(listOf(hostA, hostB)) { false }
        assertEquals(200, owes.sent)
        assertEquals(200, counts.arrived + net.lostCount, "all that the receiver's ring could hold arrived, none was stuck in the sender")
    }

    /**
     * A turn that ends at its bound with a machine that still owes asks for the next turn at once: no datagram comes in, so nothing
     * else would wake the loop. Driven by the host's own wakes alone, where [run] goes on for as long as datagrams move.
     */
    @Test
    fun aTurnEndedAtItsBoundAsksForTheNextWhileTheMachineStillOwes() {
        val net = VirtualDatagramNet(memory)
        val owes = Owes(a, b, 200)
        val host =
            DatagramHost(
                owes,
                memory,
                HostOptions.Default.withSlots(DatagramSlots.of(8, 1500.bytes)),
            ).also { it.add(a, net.link(a)) }
        assertEquals(DatagramWake.at(Nanos(0)), host.turn(Nanos(0)))
        assertEquals(8 * 8, owes.sent, "eight rounds of eight slots")
        var turns = 1
        while (host.turn(Nanos(0)) == DatagramWake.at(Nanos(0))) turns++
        assertEquals(200, owes.sent)
        assertEquals(3, turns, "turns that asked for another")
    }

    private class AsksOnUnroutableEnd(
        private val end: PeerKey,
    ) : Recording() {
        var flushes = 0

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            flushes++
            out.buffer(end) // asks for room on an end no link carries, and writes nothing
            return DatagramWake.Idle
        }
    }

    /** A17: asking for a buffer on an unroutable end is not a send: told once, counted as no datagram, and no extra flush rounds. */
    @Test
    fun askingForABufferOnAnUnroutableEndIsNotARefusalAndDrivesNoRounds() {
        val net = VirtualDatagramNet(memory)
        val machine = AsksOnUnroutableEnd(PeerKey.v4(9999, 0x0A0000FEu))
        val host = DatagramHost(machine, memory).also { it.add(a, net.link(a)) }
        host.turn(Nanos(0))
        assertEquals(1, machine.flushes, "one flush, not up to eight rounds")
        assertEquals(1, machine.refusals.size, "told once, as the machine asked on an end no link carries")
        assertEquals(0L, host.datagramsRefused + host.datagramsDropped, "no datagram was refused or dropped")
    }

    private class SendsFromTo(
        private val from: PeerKey,
        private val to: PeerKey,
    ) : Recording() {
        private var done = false

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            if (!done) {
                done = true
                out.buffer(from).writeByte(1)
                out.cut(to)
            }
            return DatagramWake.Idle
        }
    }

    /** A12: a refusal names the end the machine wrote from, not the key the wildcard link is hosted under. */
    @Test
    fun aRefusalNamesTheEndTheMachineSentFromAndNotTheWildcardKey() {
        val net = VirtualDatagramNet(memory)
        val wildcard = PeerKey.v4(5000, 0L)
        val named = a
        val gone = PeerKey.v4(7000, 0x0A0000FFu)
        val machine = SendsFromTo(named, gone)
        val host = DatagramHost(machine, memory).also { it.add(wildcard, net.link(wildcard)) }
        host.turn(Nanos(0))
        assertEquals(listOf(named), machine.refusals.map { it.on })
    }

    /** A10: one wildcard link of the dual-stack family carries an IPv4 end the machine names. */
    @Test
    fun aDualStackWildcardLinkCarriesAnIpv4End() {
        val net = VirtualDatagramNet(memory)
        val dual = PeerKey.v6(5000, 0L, 0L)
        val machine = SendsFromTo(a, b)
        val counts = Counts()
        val hostA = DatagramHost(machine, memory).also { it.add(dual, net.link(dual)) }
        val hostB = DatagramHost(counts, memory).also { it.add(b, net.link(b)) }
        net.run(listOf(hostA, hostB)) { false }
        assertTrue(machine.refusals.isEmpty(), "the IPv4 end was carried: ${machine.refusals.map { it.why }}")
        assertEquals(1, counts.arrived)
    }

    /** A18: a lost link is not hosted under its key any more: the key can be added again. */
    @Test
    fun aLostLinkFreesItsKeyForANewLink() {
        val net = VirtualDatagramNet(memory)
        val machine = Counts()
        val host = DatagramHost(machine, memory)
        val first = net.link(a)
        assertEquals(LinkAdded.Added, host.add(a, first))
        first.close()
        host.turn(Nanos(0))
        assertEquals(listOf(a), machine.lost)
        assertEquals(0, host.linkCount)
        val net2 = VirtualDatagramNet(memory)
        assertEquals(LinkAdded.Added, host.add(a, net2.link(a)))
        assertEquals(1, host.linkCount)
    }

    /** A19: when the sixteen reads of a turn were all refusals, the host says more may be waiting. */
    @Test
    fun sixteenRefusalsInARowDoNotEndTheReadWithoutSayingMoreWaits() {
        val net = VirtualDatagramNet(memory)
        val machine = Counts()
        val link = net.link(a)
        val host = DatagramHost.paced(machine, memory, DatagramHost.Pace(maxRounds = 1)).also { it.add(a, link) }
        repeat(20) { link.refusePeer(b) }
        val wake = host.turn(Nanos(0))
        assertEquals(16, machine.refusals.size)
        assertTrue(!wake.isIdle, "the next turn is asked for at once")
        host.turn(Nanos(1))
        assertEquals(20, machine.refusals.size)
    }

    /** The virtual link leaves the receiver's block position and limit as it found them, as the real engines do. */
    @Test
    fun theVirtualLinkLeavesTheReceiversPositionAndLimitAlone() {
        val net = VirtualDatagramNet(memory)
        val link = net.link(a)
        val sender = net.link(b)
        val outbox = DatagramOutbox(sender, memory, 4, 1500)
        outbox.buffer(b).writeByte(7)
        assertEquals(Put.Taken, outbox.cut(a))
        sender.send(outbox)
        val inbox = DatagramInbox(memory, 4, 1500)
        val position = inbox.memory.position()
        val limit = inbox.memory.limit()
        assertTrue(link.receive(inbox) is ReceiveResult.Got)
        assertEquals(position, inbox.memory.position())
        assertEquals(limit, inbox.memory.limit())
    }
}
