@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.outcome.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.LinkKey
import com.ditchoom.sansio.Nanos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** When a machine hears that it can use a path, and how that news and the others come through the layers above the host. */
class PathReadyTests {
    private val a = PeerKey.v4(1001, 0x0A000001L)
    private val b = PeerKey.v4(1002, 0x0A000001L)
    private val far = PeerKey.v4(2000, 0x0A000002L)
    private val net = VirtualDatagramNet(BufferFactory.Default, latencyNanos = 0L)

    /** Every call in order, as words. */
    private open class Diary : DatagramMachine {
        val calls = ArrayList<String>()
        val infos = ArrayList<LinkInfo>()
        var onAsked: (DatagramOutlet) -> Unit = {}

        override fun onReady(
            peer: PeerKey,
            on: PeerKey,
            info: LinkInfo,
            now: Nanos,
        ) {
            calls += "ready ${on.port} with ${peer.port}"
            infos += info
        }

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) {
            calls += "datagram ${d.on.port} from ${d.from.port}"
        }

        override fun onCut(
            from: PeerKey,
            on: PeerKey,
            now: Nanos,
        ) {
            calls += "cut ${on.port} from ${from.port}"
        }

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal.PeerRefusal,
            now: Nanos,
        ) {
            calls += "refused ${peer.port} at ${on.port}"
        }

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal.LinkRefusal,
            now: Nanos,
        ) {
            calls += "lost ${on.port}: $why"
        }

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            onAsked(out)
            return DatagramWake.Idle
        }
    }

    private fun sendFrom(
        from: PeerKey,
        to: PeerKey,
    ) {
        val link = net.link(from)
        val outbox = DatagramOutbox(link, BufferFactory.Default, 1, 100)
        outbox.buffer(PeerKey.Unknown).writeByte(1)
        outbox.cut(to)
        link.send(outbox)
        outbox.free()
        link.close()
    }

    @Test
    fun anEndIsReadyOnceAndBeforeItsFirstDatagram() {
        val diary = Diary()
        val host = DatagramHost(diary, BufferFactory.Default)
        assertSame(LinkAdded.Added, host.add(a, net.link(a)))
        sendFrom(far, a)
        assertEquals(emptyList(), diary.calls, "nothing is told outside a turn")
        host.turn(net.now)
        host.turn(net.now)
        assertEquals(listOf("ready 1001 with 0", "datagram 1001 from 2000"), diary.calls)
        assertEquals(true, LinkTells.ArrivalAddress in diary.infos.single()[LinkFacts.Tells], "the link's own facts")
        host.close(net.now)
    }

    /** A machine that adds an end while it is asked to write hears of it in the same turn: nothing else may ever wake it. */
    @Test
    fun anEndTheMachineAddsFromInsideItsFlushIsReadyInTheSameTurn() {
        val diary = Diary()
        val host = DatagramHost(diary, BufferFactory.Default)
        assertSame(LinkAdded.Added, host.add(a, net.link(a)))
        diary.onAsked = {
            diary.onAsked = {}
            assertSame(LinkAdded.Added, host.add(b, net.link(b)))
        }
        host.turn(net.now)
        assertEquals(listOf("ready 1001 with 0", "ready 1002 with 0"), diary.calls)
        host.close(net.now)
    }

    @Test
    fun anEndThatIsGoneBeforeItsFirstTurnIsOnlyTheLostOne() {
        val diary = Diary()
        val host = DatagramHost(diary, BufferFactory.Default)
        assertSame(LinkAdded.Added, host.add(a, net.link(a)))
        assertSame(LinkAdded.Added, host.add(b, net.link(b)))
        host.remove(a, net.now)
        host.turn(net.now)
        assertEquals(listOf("lost 1001: Closed", "ready 1002 with 0"), diary.calls)
        host.close(net.now)
    }

    /** What a layer over the host learned, which it tells the machine above it. */
    private val proven = LinkKey("proven", "nobody")

    /** A layer that shakes hands on the first datagram, calls its peer by a name of its own, and keeps one of its peers to itself. */
    private inner class Shaking(
        upper: DatagramMachine,
        private val named: PeerKey,
        private val own: PeerKey,
    ) : PassingLayer(upper) {
        private var below = LinkInfo.Nothing

        override fun nameAbove(
            peer: PeerKey,
            on: PeerKey,
        ): NameAbove = if (peer == own) NameAbove.Unheard else NameAbove.As(if (peer == PeerKey.Unknown) peer else named, on)

        override fun onReady(
            peer: PeerKey,
            on: PeerKey,
            info: LinkInfo,
            now: Nanos,
        ) {
            below = info
        }

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) = upper.onReady(named, d.on, below.with(proven, "far"), now)

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake = upper.onFlush(out, now)

        fun end(now: Nanos) = upper.onLinkLost(a, DatagramRefusal.LinkRefusal.Layer(End.PeerFinished), now)
    }

    @Test
    fun aLayerTellsWhenItsOwnPathIsReadyAndPassesOnTheOtherNewsByItsOwnNames() {
        val diary = Diary()
        val named = PeerKey.v4(7, 1L)
        val relay = PeerKey.v4(3478, 1L)
        val layer = Shaking(diary, named, relay)
        val host = DatagramHost(layer, BufferFactory.Default)
        val link = net.link(a)
        assertSame(LinkAdded.Added, host.add(a, link))
        host.turn(net.now)
        assertEquals(emptyList(), diary.calls, "the link is ready and the layer is not")
        sendFrom(far, a)
        host.turn(net.now)
        assertEquals("far", diary.infos.single()[proven])
        assertEquals(true, LinkTells.ArrivalAddress in diary.infos.single()[LinkFacts.Tells])
        link.refusePeer(far)
        link.refusePeer(relay)
        host.turn(net.now)
        layer.onCut(far, a, net.now)
        layer.end(net.now)
        assertEquals(
            listOf("ready 1001 with 7", "refused 7 at 1001", "cut 1001 from 7", "lost 1001: Layer(why=${End.PeerFinished})"),
            diary.calls,
        )
        host.close(net.now)
        assertEquals("lost 1001: Closed", diary.calls.last())
    }
}
