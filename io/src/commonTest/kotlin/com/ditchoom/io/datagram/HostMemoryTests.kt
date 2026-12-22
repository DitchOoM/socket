@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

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
        val memory = HostMemory(factory, DatagramSlots(4, 100))
        val net = VirtualDatagramNet(BufferFactory.Default)
        val talkers = List(50) { Talker(key(it), it) }
        val hosts =
            talkers.mapIndexed { i, talker ->
                DatagramHost(talker, factory, memory = DatagramHost.LinkMemory.Shared(memory)).also {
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
        val host = DatagramHost(Talker(key(1), 1), BufferFactory.Default, seats = seats)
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
        val host = DatagramHost(Talker(key(1), 1), BufferFactory.Default, seats = refusing)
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
