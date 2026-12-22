@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.Fate
import com.ditchoom.io.testkit.datagram.ImpairedLink
import com.ditchoom.io.testkit.datagram.Impairment
import com.ditchoom.io.testkit.datagram.TooLargeOnTheWay
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.io.testkit.datagram.run
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The virtual net's FIFO is not the internet: a link in front of it reorders, duplicates and loses on the net's own clock. */
private const val MS = 1_000_000L

class ImpairedLinkTests {
    private val memory = TestMemory()
    private val a = PeerKey.v4(5000, 0x0A000101u)
    private val b = PeerKey.v4(5001, 0x0A000102u)

    @AfterTest
    fun giveBack() = memory.releaseAll()

    private class Sender(
        private val local: PeerKey,
        private val peer: PeerKey,
        private val count: Int,
        private val size: Int = 1,
    ) : Recording() {
        private var sent = 0

        override fun onDatagram(
            from: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            mark: Ecn,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            while (sent < count) {
                val buffer = out.buffer(local)
                buffer.writeByte(sent.toByte())
                for (pad in 1 until size) buffer.writeByte(0)
                if (out.cut(peer) == com.ditchoom.sansio.Put.Full) break
                sent++
            }
            return DatagramWake.Idle
        }
    }

    private class Receiver : Recording() {
        val got = ArrayList<Pair<Int, Long>>()

        override fun onDatagram(
            from: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            mark: Ecn,
            now: Nanos,
        ) {
            got += payload.readByte().toInt() to now.raw
        }

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake = DatagramWake.Idle
    }

    private fun run(
        impairment: Impairment,
        count: Int = 4,
    ): List<Pair<Int, Long>> {
        val net = VirtualDatagramNet(memory, latencyNanos = 10 * MS)
        val sender = Sender(a, b, count)
        val receiver = Receiver()
        val impaired = ImpairedLink(net, net.link(a), memory, impairment)
        val hostA = DatagramHost(sender, memory).also { it.add(a, impaired) }
        val hostB = DatagramHost(receiver, memory).also { it.add(b, net.link(b)) }
        net.run(listOf(hostA, hostB), impaired = listOf(impaired)) { false }
        return receiver.got
    }

    @Test
    fun aLaterDatagramOvertakesAnEarlierOne() {
        val got = run(Impairment { index, _, _, _ -> if (index == 0) Fate.After(30 * MS) else Fate.After(0) }, count = 3)
        assertEquals(listOf(1, 2, 0), got.map { it.first })
        assertEquals(40 * MS, got.last().second, "30 ms held, then 10 ms of latency")
    }

    @Test
    fun aDuplicateArrivesTwiceAtItsTwoTimes() {
        val got = run(Impairment { index, _, _, _ -> if (index == 1) Fate.Twice(0, 25 * MS) else Fate.After(0) }, count = 3)
        assertEquals(listOf(0 to 10 * MS, 1 to 10 * MS, 2 to 10 * MS, 1 to 35 * MS).sortedBy { it.second }, got.sortedBy { it.second })
    }

    @Test
    fun aLostDatagramNeverArrives() {
        val got = run(Impairment { index, _, _, _ -> if (index == 2) Fate.Lost else Fate.After(0) })
        assertEquals(listOf(0, 1, 3), got.map { it.first })
    }

    private fun shrunkWhileHeld(onTheWay: TooLargeOnTheWay): Pair<List<Pair<Int, Long>>, List<Refusal>> {
        val net = VirtualDatagramNet(memory, latencyNanos = 10 * MS)
        net.tooLargeOnTheWay = onTheWay
        val sender = Sender(a, b, count = 1, size = 100)
        val receiver = Receiver()
        val senderLink = net.link(a)
        val impaired = ImpairedLink(net, senderLink, memory, Impairment { _, _, _, _ -> Fate.After(5 * MS) })
        val hostA = DatagramHost(sender, memory).also { it.add(a, impaired) }
        val hostB = DatagramHost(receiver, memory).also { it.add(b, net.link(b)) }
        // The route gets smaller than the held datagram while it is held.
        net.run(listOf(hostA, hostB), impaired = listOf(impaired), beforeTurn = {
            if (impaired.sent ==
                1
            ) {
                senderLink.lowerMtu(50)
            }
        }) { false }
        return receiver.got to sender.refusals
    }

    @Test
    fun aHeldDatagramThatNoLongerFitsIsABlackHoleByDefault() {
        val (got, refusals) = shrunkWhileHeld(TooLargeOnTheWay.BlackHole)
        assertEquals(emptyList(), got)
        assertEquals(emptyList(), refusals)
    }

    @Test
    fun aHeldDatagramThatNoLongerFitsCanBeToldToItsSender() {
        val (got, refusals) = shrunkWhileHeld(TooLargeOnTheWay.Refuse)
        assertEquals(emptyList(), got)
        assertEquals(1, refusals.size)
        assertEquals(b, refusals.single().peer)
        assertEquals(50L, ((refusals.single().why) as DatagramRefusal.PeerRefusal.TooLarge.Over).limit.inWholeBytes)
    }
}
