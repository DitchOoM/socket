@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.testkit.LiveBuffers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Hosts of one loop over one [HostMemory], and the seats a loop is told of. */
class HostMemoryTests {
    private class Counting(
        private val inner: BufferFactory = BufferFactory.Default,
    ) : BufferFactory by inner {
        var made = 0

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            made++
            return inner.allocate(size, byteOrder)
        }
    }

    /** Sends [owed] datagrams of its own number to [to], and keeps what it heard. */
    private class Talker(
        private val local: PeerKey,
        private val number: Int,
    ) : DatagramMachine {
        val heard = ArrayList<Pair<PeerKey, Int>>()
        var to: PeerKey = PeerKey.Unknown
        var owed = 0

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) {
            heard += d.from to d.payload.get(d.payload.position()).toInt()
        }

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal.PeerRefusal,
            now: Nanos,
        ) = Unit

        override fun onReady(
            peer: PeerKey,
            on: PeerKey,
            info: LinkInfo,
            now: Nanos,
        ) = Unit

        override fun onCut(
            from: PeerKey,
            on: PeerKey,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal.LinkRefusal,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            while (owed > 0) {
                val room = out.buffer(local)
                if (room.remaining() == 0) break
                room.writeByte(number.toByte())
                if (out.cut(to) == Put.Full) break
                owed--
            }
            return DatagramWake.Idle
        }
    }

    private fun key(n: Int) = PeerKey.v4(1000 + n, 0x0A000001L)

    @Test
    fun hostsThatShareTheirMemoryAllocateNoneEachAndKeepTheirDatagramsApart() {
        val factory = Counting()
        val memory = HostMemory(factory, DatagramSlots.of(4, 100.bytes))
        val net = VirtualDatagramNet(BufferFactory.Default)
        val talkers = List(50) { Talker(key(it), it) }
        val hosts =
            talkers.mapIndexed { i, talker ->
                DatagramHost.onLoop(talker, factory, HostOptions.Default, LinkSeats.Nobody, memory).also {
                    assertSame(LinkAdded.Added, it.add(key(i), net.link(key(i))))
                }
            }
        val afterOpening = factory.made
        // Each to the next one, all written before any is read: a shared block that was still in use would be overwritten here.
        talkers.forEachIndexed { i, t ->
            t.to = key((i + 1) % talkers.size)
            t.owed = 2
        }
        hosts.forEach { it.turn(net.now) }
        hosts.forEach { it.turn(net.now) }
        talkers.forEachIndexed { i, t ->
            val before = (i + talkers.size - 1) % talkers.size
            assertEquals(listOf(key(before) to before, key(before) to before), t.heard, "talker $i")
        }
        assertEquals(1, memory.blocksMade, "one block served every host in turn")
        assertEquals(1, factory.made - afterOpening, "nothing but that block was allocated for datagrams")
        hosts.forEach { it.close(net.now) }
        memory.free()
    }

    /** Keeps the payload it was lent, which a machine must not. */
    private class Keeps(
        local: PeerKey,
    ) : DatagramMachine by Talker(local, 0) {
        lateinit var kept: ReadBuffer
        var shown = 0

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) {
            kept = d.payload
            shown = d.payload.remaining()
        }
    }

    @Test
    fun aPayloadShowsItsOwnDatagramAndNothingOnceTheCallIsOver() {
        val taken = LiveBuffers(BufferFactory.Default)
        val memory = HostMemory(taken, DatagramSlots.of(4, 100.bytes))
        val net = VirtualDatagramNet(taken)
        val keeper = Keeps(key(0))
        val talker = Talker(key(1), 1)
        val first = DatagramHost.onLoop(keeper, taken, HostOptions.Default, LinkSeats.Nobody, memory)
        val second = DatagramHost.onLoop(talker, taken, HostOptions.Default, LinkSeats.Nobody, memory)
        assertSame(LinkAdded.Added, first.add(key(0), net.link(key(0))))
        assertSame(LinkAdded.Added, second.add(key(1), net.link(key(1))))

        fun say(
            to: PeerKey,
            byte: Byte,
        ) {
            val link = net.link(PeerKey.v4(5000 + byte, 0x0A000001L))
            val outbox = DatagramOutbox(link, taken, 1, 100)
            outbox.buffer(PeerKey.Unknown).writeByte(byte)
            assertEquals(Put.Taken, outbox.cut(to))
            link.send(outbox)
            outbox.free()
            link.close()
        }
        say(key(0), 7)
        first.turn(net.now)
        assertEquals(1, keeper.shown)
        assertEquals(0, keeper.kept.remaining(), "the call is over")
        say(key(1), 8)
        second.turn(net.now)
        assertEquals(listOf(8), talker.heard.map { it.second })
        assertEquals(0, keeper.kept.remaining(), "another machine's datagram came to the same slot")
        assertTrue(keeper.kept.limit() <= 100, "a payload covers its slot and not the block")
        first.close(net.now)
        second.close(net.now)
        memory.free()
        taken.assertNoneLive()
    }

    @Test
    fun aLinkIsSeatedBeforeItIsHostedAndUnseatedBeforeItIsClosed() {
        val said = ArrayList<String>()
        val net = VirtualDatagramNet(BufferFactory.Default)
        val seats =
            object : LinkSeats {
                override fun seat(link: DatagramLink): Seated {
                    said += "seat"
                    return Seated.Yes
                }

                override fun unseat(link: DatagramLink) {
                    said += "unseat"
                }
            }
        val link = Told(net.link(key(1)), said)
        val host =
            DatagramHost.onLoop(
                Talker(key(1), 1),
                BufferFactory.Default,
                HostOptions.Default,
                seats,
                HostMemory(BufferFactory.Default),
            )
        assertSame(LinkAdded.Added, host.add(key(1), link))
        host.turn(net.now)
        host.remove(key(1), net.now)
        assertEquals(listOf("seat", "unseat", "close"), said)
        host.close(net.now)
    }

    @Test
    fun aLinkTheLoopCannotWaitOnIsNotHostedAndNotClosed() {
        val said = ArrayList<String>()
        val net = VirtualDatagramNet(BufferFactory.Default)
        val refusing =
            object : LinkSeats {
                override fun seat(link: DatagramLink): Seated = Seated.NotDriven

                override fun unseat(link: DatagramLink) {
                    said += "unseat"
                }
            }
        val link = Told(net.link(key(1)), said)
        val host =
            DatagramHost.onLoop(
                Talker(key(1), 1),
                BufferFactory.Default,
                HostOptions.Default,
                refusing,
                HostMemory(BufferFactory.Default),
            )
        assertSame(LinkAdded.NotDriven, host.add(key(1), link))
        assertEquals(0, host.linkCount)
        assertEquals(emptyList(), said)
        host.close(net.now)
        link.close()
    }

    private class Told(
        private val inner: DatagramLink,
        private val said: MutableList<String>,
    ) : DatagramLink by inner {
        override fun close(): LinkClosed {
            said += "close"
            return inner.close()
        }
    }
}
