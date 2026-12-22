@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    ExperimentalForeignApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.receive
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.udp.qnet.QN_EAGAIN
import com.ditchoom.udp.qnet.QN_ECONNREFUSED
import com.ditchoom.udp.qnet.QN_EMSGSIZE
import com.ditchoom.udp.qnet.QN_ENOBUFS
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Passes of many datagrams on the epoll engine, in each batching it has: what `sendmmsg`, `UDP_SEGMENT` groups, `recvmmsg` and
 * `UDP_GRO` carry arrives intact, in order, and with every datagram's boundary where the sender put it.
 */
internal class EpollBatchedPassTests {
    private val rigs = ArrayList<LinkRig>()

    @AfterTest
    fun closeAll() = rigs.forEach { it.close() }

    private fun rig(
        batching: UdpBatching,
        local: PeerKey = loopback4(),
        slots: Int = 64,
        slotBytes: Int = 1500,
    ): LinkRig {
        val engine = PosixDatagramEngine(BufferFactory.deterministic())
        return LinkRig(openOn(engine, specOf(local, batching = batching)), slots, slotBytes).also { rigs += it }
    }

    private fun payload(
        index: Int,
        size: Int,
    ) = ByteArray(size) { (index * 7 + it).toByte() }

    private fun intact(batching: UdpBatching) {
        val a = rig(batching)
        val b = rig(batching)
        // Equal sizes (one UDP_SEGMENT group), then smaller, then a longer one that cannot join the group before it, then equal again.
        val sizes = List(20) { 1200 } + listOf(700) + listOf(1400) + List(10) { 900 } + listOf(1, 2, 3)
        sizes.forEachIndexed { i, size -> a.queue(b.local, payload(i, size)) }
        assertEquals(List(sizes.size) { RecordOutcome.Sent }, a.flush())
        val got = b.receive(sizes.size)
        assertEquals(sizes.mapIndexed { i, size -> payload(i, size).toList() }, got.map { it.second })
        assertTrue(got.all { it.first == a.local })
    }

    @Test
    fun aPassOfDatagramsOfSeveralSizesArrivesIntactWithOneDatagramPerCall() = intact(UdpBatching.OneDatagramPerCall)

    @Test
    fun aPassOfDatagramsOfSeveralSizesArrivesIntactWithSeveralPerCall() = intact(UdpBatching.WithoutSegments)

    @Test
    fun aPassOfDatagramsOfSeveralSizesArrivesIntactWithSegmentsAndCoalescing() = intact(UdpBatching.Newest)

    @Test
    fun datagramsToTwoPeersInOnePassEachGoToTheirOwn() {
        val a = rig(UdpBatching.Newest)
        val b = rig(UdpBatching.Newest)
        val c = rig(UdpBatching.Newest)
        for (i in 0 until 10) a.queue(if (i % 2 == 0) b.local else c.local, payload(i, 800))
        assertEquals(List(10) { RecordOutcome.Sent }, a.flush())
        assertEquals((0 until 10 step 2).map { payload(it, 800).toList() }, b.receive(5).map { it.second })
        assertEquals((1 until 10 step 2).map { payload(it, 800).toList() }, c.receive(5).map { it.second })
    }

    @Test
    fun aCoalescingReceiverWithFewSlotsGetsAWholeBurstAcrossSeveralPasses() {
        val a = rig(UdpBatching.Newest)
        val b = rig(UdpBatching.Newest, slots = 4)
        assertIs<ReceiveBatching.Coalesced>(b.link.capability.receive)
        repeat(48) { a.queue(b.local, payload(it, 1000)) }
        a.flush()
        var backlogs = 0
        val got = ArrayList<List<Byte>>()
        while (got.size < 48) {
            when (val result = b.link.receive(b.inbox)) {
                is ReceiveResult.Got -> got += slots(b, result.count)
                is ReceiveResult.Backlog -> {
                    backlogs++
                    got += slots(b, result.count)
                }
                ReceiveResult.Empty -> b.awaitReadable()
                is ReceiveResult.Refused -> error("refused ${result.refusal}")
                is ReceiveResult.PeerRefused -> Unit // a hint about one peer: read on
            }
        }
        assertEquals((0 until 48).map { payload(it, 1000).toList() }, got)
        assertTrue(backlogs > 0, "four slots cannot hold forty-eight datagrams without saying more waits")
    }

    private fun slots(
        rig: LinkRig,
        count: Int,
    ): List<List<Byte>> =
        (0 until count)
            .map { i ->
                val view = rig.inbox.view(i)
                List(view.remaining()) { view.readByte() }
            }.also { rig.inbox.release() }

    @Test
    fun aDatagramLargerThanASlotOnACoalescingLinkIsCountedAndDroppedWithItsNeighboursKept() {
        val a = rig(UdpBatching.Newest)
        val b = rig(UdpBatching.Newest, slotBytes = 100)
        a.queue(b.local, payload(0, 100))
        a.queue(b.local, payload(1, 400))
        a.queue(b.local, payload(2, 50))
        a.flush()
        val kept = ArrayList<List<Byte>>()
        while (kept.size < 2 || b.inbox.truncatedCount < 1L) {
            when (val result = b.link.receive(b.inbox)) {
                is ReceiveResult.Got -> kept += slots(b, result.count)
                is ReceiveResult.Backlog -> kept += slots(b, result.count)
                ReceiveResult.Empty -> b.awaitReadable()
                is ReceiveResult.Refused -> error("refused ${result.refusal}")
                is ReceiveResult.PeerRefused -> Unit // a hint about one peer: read on
            }
        }
        assertEquals(1L, b.inbox.truncatedCount)
        assertEquals(listOf(payload(0, 100).toList(), payload(2, 50).toList()), kept)
    }

    // What a full interface queue or socket looks like cannot be forced on loopback, where a datagram is delivered as it is sent: the
    // classification is what is proved, here, for every code the send path can meet.
    @Test
    fun theKernelsAnswersAreMappedToTheRefusalsTheLinkActsOn() {
        assertSame(DatagramRefusal.NotNow.WouldBlock, refusalOfQnet(QN_EAGAIN, 0))
        assertSame(DatagramRefusal.NotNow.NoBuffers, refusalOfQnet(QN_ENOBUFS, 0))
        assertSame(DatagramRefusal.PeerRefusal.Unreachable.Port, refusalOfQnet(QN_ECONNREFUSED, 0))
        assertIs<DatagramRefusal.PeerRefusal.TooLarge.Over>(refusalOfQnet(QN_EMSGSIZE, 1200))
        assertSame(DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown, refusalOfQnet(QN_EMSGSIZE, 0))
        assertTrue(isPerPeer(refusalOfQnet(QN_EMSGSIZE, 0)) && isPerPeer(refusalOfQnet(QN_ECONNREFUSED, 0)))
        assertTrue(!isPerPeer(DatagramRefusal.NotNow.WouldBlock) && !isPerPeer(DatagramRefusal.NotNow.NoBuffers))
    }
}
