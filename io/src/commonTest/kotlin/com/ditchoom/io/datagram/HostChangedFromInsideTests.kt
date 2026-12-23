@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.testkit.LiveBuffers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** A machine that changes its host from inside its own callback: what it was lent stays memory until the host is out of the call. */
class HostChangedFromInsideTests {
    /** Memory that counts what is freed. */
    private class Freed(
        private val inner: BufferFactory = BufferFactory.deterministic(),
    ) : BufferFactory by inner {
        var made = 0
        var freed = 0

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            made++
            return Block(inner.allocate(size, byteOrder))
        }

        private inner class Block(
            private val memory: PlatformBuffer,
        ) : PlatformBuffer by memory {
            override fun freeNativeMemory() {
                freed++
                memory.freeNativeMemory()
            }
        }
    }

    private class Scripted(
        private val local: PeerKey,
        private val memory: Freed,
    ) : DatagramMachine {
        var heard = 0
        var refused = 0
        val refusals = ArrayList<Pair<PeerKey, PeerKey>>()
        val lost = ArrayList<PeerKey>()
        val freedInside = ArrayList<Int>()
        var onHeard: () -> Unit = {}
        var onAsked: (DatagramOutlet) -> Unit = {}
        var onLost: () -> Unit = {}
        var onRefused: () -> Unit = {}

        private inline fun inside(act: () -> Unit) {
            val before = memory.freed
            act()
            freedInside += memory.freed - before
        }

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) {
            heard++
            inside(onHeard)
        }

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal.PeerRefusal,
            now: Nanos,
        ) {
            refused++
            refusals += peer to on
            onRefused()
        }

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
        ) {
            lost += on
            onLost()
        }

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            inside { onAsked(out) }
            return DatagramWake.Idle
        }

        override fun toString() = "Scripted($local)"
    }

    private val wires = LiveBuffers(BufferFactory.Default)
    private val net = VirtualDatagramNet(wires)
    private val memory = Freed()
    private val here = PeerKey.v4(1001, 0x0A000001L)
    private val second = PeerKey.v4(1002, 0x0A000001L)
    private val far = PeerKey.v4(2000, 0x0A000001L)
    private val machine = Scripted(here, memory)
    private val host = DatagramHost(machine, memory, HostOptions.Default.withSlots(DatagramSlots.of(4, 100.bytes)))

    private fun hear(datagrams: Int) {
        val link = net.link(far)
        val outbox = DatagramOutbox(link, wires, datagrams, 100)
        repeat(datagrams) {
            outbox.buffer(PeerKey.Unknown).writeByte(it.toByte())
            outbox.cut(here)
        }
        link.send(outbox)
        outbox.free()
        link.close()
    }

    /** Counts the reads it is given after it was closed. */
    private class Watched(
        private val link: DatagramLink,
    ) : DatagramLink by link {
        private var closed = false
        var readsAfterClose = 0

        override fun receive(into: ReceiveRecords): ReceiveResult {
            if (closed) readsAfterClose++
            return link.receive(into)
        }

        override fun close(): LinkClosed {
            closed = true
            return link.close()
        }
    }

    /** A read that brings word of a peer is followed by another, but not on a link that the machine gave up when it heard the word. */
    private fun aLinkGivenUpOnWordOfAPeerIsReadNoMore(giveUp: () -> Unit) {
        val wire = net.link(here)
        val link = Watched(wire)
        assertSame(LinkAdded.Added, host.add(here, link))
        wire.refusePeer(far)
        machine.onRefused = giveUp
        host.turn(net.now)
        assertEquals(1, machine.refused)
        assertEquals(listOf(here), machine.lost)
        assertEquals(0, link.readsAfterClose)
        nothingLeft()
    }

    @Test
    fun aLinkRemovedOnWordOfAPeerIsReadNoMore() = aLinkGivenUpOnWordOfAPeerIsReadNoMore { host.remove(here, net.now) }

    @Test
    fun aHostClosedOnWordOfAPeerReadsNoMore() = aLinkGivenUpOnWordOfAPeerIsReadNoMore { host.close(net.now) }

    private fun nothingLeft() {
        host.close(net.now)
        assertEquals(memory.made, memory.freed, "blocks given back")
        // Every link the host had is closed, so what they held is back too, whether it was closed from inside a call or not.
        wires.assertNoneLive()
    }

    @Test
    fun aLinkRemovedWhileItsDatagramsAreHandedOnKeepsItsMemoryUntilTheTurnEnds() {
        assertSame(LinkAdded.Added, host.add(here, net.link(here)))
        assertSame(LinkAdded.Added, host.add(second, net.link(second)))
        hear(3)
        machine.onHeard = { host.remove(here, net.now) }
        host.turn(net.now)
        assertEquals(1, machine.heard, "nothing is heard on an end that is gone")
        assertEquals(listOf(here), machine.lost)
        assertEquals(0, machine.freedInside.sum(), "freed while the machine held it")
        assertEquals(2, memory.freed, "freed once the turn was over")
        assertEquals(1, host.linkCount)
        nothingLeft()
    }

    @Test
    fun aHostClosedWhileADatagramIsHandedOnKeepsItsMemoryUntilTheTurnEnds() {
        assertSame(LinkAdded.Added, host.add(here, net.link(here)))
        hear(3)
        machine.onHeard = { host.close(net.now) }
        assertEquals(DatagramWake.Idle, host.turn(net.now))
        assertEquals(1, machine.heard)
        assertEquals(listOf(0), machine.freedInside, "one callback, and nothing freed in it: a closed host asks for no flush")
        assertEquals(memory.made, memory.freed)
        nothingLeft()
    }

    @Test
    fun roomLentToAMachineThatRemovesItsLinkIsStillRoom() {
        assertSame(LinkAdded.Added, host.add(here, net.link(here)))
        machine.onAsked = { out ->
            val room = out.buffer(here)
            host.remove(here, net.now)
            room.writeByte(1)
            out.cut(far)
        }
        host.turn(net.now)
        assertEquals(listOf(0), machine.freedInside)
        assertEquals(0L, host.datagramsOut, "a link that is gone sends nothing")
        nothingLeft()
    }

    /** A machine is never called from inside a call of its own: it hears of the end it gave up when that call has returned, and before the next. */
    @Test
    fun aMachineThatRemovesALinkIsToldOnceItsOwnCallIsOver() {
        assertSame(LinkAdded.Added, host.add(here, net.link(here)))
        assertSame(LinkAdded.Added, host.add(second, net.link(second)))
        val order = ArrayList<String>()
        machine.onLost = {
            order += "lost begins"
            if (machine.lost.size == 1) host.remove(second, net.now)
            order += "lost ends"
        }
        machine.onHeard = {
            order += "heard begins"
            host.remove(here, net.now)
            order += "heard ends"
        }
        machine.onAsked = { order += "asked" }
        hear(1)
        host.turn(net.now)
        assertEquals(listOf("heard begins", "heard ends", "lost begins", "lost ends", "lost begins", "lost ends", "asked"), order)
        assertEquals(listOf(here, second), machine.lost)
        nothingLeft()
    }

    @Test
    fun aHostClosedInItsFlushCallsTheMachineNoMoreButToSayWhatIsLost() {
        assertSame(LinkAdded.Added, host.add(here, net.link(here)))
        machine.onAsked = { out ->
            // An end no link carries, which the machine would be told of after the flush.
            assertEquals(0, out.buffer(far).remaining())
            host.close(net.now)
        }
        assertEquals(DatagramWake.Idle, host.turn(net.now))
        assertEquals(listOf(here), machine.lost)
        assertEquals(0, machine.refused)
        val refused = net.link(here)
        assertEquals(LinkAdded.HostClosed, host.add(here, refused), "a closed host takes no link")
        refused.close()
        nothingLeft()
    }

    @Test
    fun aMachineToldOfOneLostLinkMayRemoveAnother() {
        assertSame(LinkAdded.Added, host.add(here, net.link(here)))
        assertSame(LinkAdded.Added, host.add(second, net.link(second)))
        machine.onLost = {
            host.remove(here, net.now)
            host.remove(second, net.now)
        }
        host.close(net.now)
        assertEquals(listOf(here, second), machine.lost)
        nothingLeft()
    }

    /** The two ends swapped, say: every datagram that no link can carry is told in the turn that wrote it, by the names it was given. */
    @Test
    fun aDatagramFromAnEndTheHostHasNotIsToldInTheSameTurnHoweverManyThereAre() {
        assertSame(LinkAdded.Added, host.add(here, net.link(here)))
        val payload = memory.allocate(1.bytes)
        payload.writeByte(1)
        payload.resetForRead()
        var owed = 40
        machine.onAsked = { out -> while (owed > 0 && out.put(here, far, payload) == Put.Taken) owed-- }
        host.turn(net.now)
        assertEquals(0, owed)
        assertEquals(List(40) { here to far }, machine.refusals)
        payload.freeNativeMemory()
        nothingLeft()
    }

    @Test
    fun aMachineThatThrowsLeavesAHostThatCanBeClosed() {
        assertSame(LinkAdded.Added, host.add(here, net.link(here)))
        machine.onAsked = {
            host.remove(here, net.now)
            throw IllegalStateException("the machine's")
        }
        assertEquals("the machine's", runCatching { host.turn(net.now) }.exceptionOrNull()?.message)
        assertEquals(2, memory.freed, "the turn is over")
        nothingLeft()
    }
}
