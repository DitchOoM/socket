@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, InternalSocketApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.RoomWake
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import java.net.NetworkInterface
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The JDK engine on real loopback sockets: what each verb of the link does, with no fake under it. */
class JdkDatagramEngineTests {
    private val engine = JdkDatagramEngine()
    private val rigs = ArrayList<LinkRig>()

    private fun rig(
        local: PeerKey = loopback4(),
        slots: Int = 8,
        slotBytes: Int = 1500,
        peering: Peering = Peering.Unconnected,
    ): LinkRig = LinkRig(openOn(engine, specOf(local, peering)), slots, slotBytes).also { rigs += it }

    private fun closeAll() = rigs.forEach { it.close() }

    private inline fun <T> tidy(block: () -> T): T =
        try {
            block()
        } finally {
            closeAll()
        }

    @Test
    fun aDatagramSentOnOneLinkArrivesOnAnotherWithItsSenderAndBytes() =
        tidy {
            val a = rig()
            val b = rig()
            assertNotEquals(0, a.local.port, "the bound port is reported")
            a.queue(b.local, bytesOf(1, 2, 3, 4, 5))
            assertEquals(listOf<RecordOutcome>(RecordOutcome.Sent), a.flush())
            val got = b.receive(1)
            assertEquals(a.local, got[0].first)
            assertEquals(listOf<Byte>(1, 2, 3, 4, 5), got[0].second)
        }

    @Test
    fun theSameSenderIsTheSameKeyObjectEachTime() =
        tidy {
            val a = rig()
            val b = rig()
            repeat(3) { a.queue(b.local, bytesOf(it)) }
            a.flush()
            val keys = ArrayList<PeerKey>()
            while (keys.size < 3) {
                val count = (b.link.receive(b.inbox) as? ReceiveResult.Got)?.count
                if (count == null) {
                    b.awaitReadable()
                    continue
                }
                for (i in 0 until count) keys += b.inbox.peer(i)
            }
            assertSame(keys[0], keys[1])
            assertSame(keys[1], keys[2])
        }

    @Test
    fun twoLocalLinksTalkBothWaysAndEachAnswersTheOtherByTheKeyItHeard() =
        tidy {
            val a = rig()
            val b = rig()
            a.queue(b.local, bytesOf(10))
            a.flush()
            val heard = b.receive(1)[0].first
            b.queue(heard, bytesOf(20))
            b.flush()
            assertEquals(listOf<Byte>(20), a.receive(1)[0].second)
        }

    @Test
    fun aDatagramToTheSameAddressInIpv6Works() =
        tidy {
            if (!hasIpv6Loopback()) return@tidy
            val a = rig(loopback6())
            val b = rig(loopback6())
            assertEquals(PeerFamily.V6, a.local.family)
            a.queue(b.local, bytesOf(6, 6))
            a.flush()
            val got = b.receive(1)[0]
            assertEquals(a.local, got.first)
            assertEquals(listOf<Byte>(6, 6), got.second)
        }

    @Test
    fun aRecordForAKeyThatNamesNoAddressIsRefusedAndTheNextOneStillGoes() =
        tidy {
            val a = rig()
            val b = rig()
            a.queue(PeerKey.Unknown, bytesOf(1))
            a.queue(b.local, bytesOf(2))
            val outcomes = a.flush()
            val refused = assertIs<RecordOutcome.Refused>(outcomes[0])
            assertSame(DatagramRefusal.NoRoute.Host, refused.reason)
            assertSame(RecordOutcome.Sent, outcomes[1])
            assertEquals(listOf<Byte>(2), b.receive(1)[0].second)
        }

    @Test
    fun aDatagramOverTheUdpLimitIsRefusedAsTooLargeAndTheNextOneStillGoes() =
        tidy {
            val a = rig(slotBytes = 70_000, slots = 2)
            val b = rig()
            a.queue(b.local, ByteArray(70_000))
            a.queue(b.local, bytesOf(9))
            val outcomes = a.flush()
            val refused = assertIs<RecordOutcome.Refused>(outcomes[0])
            assertIs<DatagramRefusal.TooLarge>(refused.reason)
            assertSame(RecordOutcome.Sent, outcomes[1])
            assertEquals(listOf<Byte>(9), b.receive(1)[0].second)
        }

    @Test
    fun aConnectedLinkToAPortNobodyHoldsIsRefusedAsPortUnreachableOnALaterSend() =
        tidy {
            val dead = rig()
            val deadKey = dead.local
            dead.close()
            val a = rig(peering = Peering.Connected(deadKey))
            a.queue(PeerKey.Unknown, bytesOf(1))
            assertSame(RecordOutcome.Sent, a.flush()[0])
            // The error of the first datagram arrives as the socket becoming readable: that is the wait, not a sleep.
            a.awaitReadable()
            a.queue(PeerKey.Unknown, bytesOf(2))
            val refused = assertIs<RecordOutcome.Refused>(a.flush()[0])
            assertSame(DatagramRefusal.PortUnreachable, refused.reason)
        }

    @Test
    fun aDatagramLargerThanASlotIsCountedAndDroppedAndOneThatJustFitsIsKept() =
        tidy {
            val a = rig(slotBytes = 400, slots = 4)
            // Capacity 1, so the datagram lands in the last slot of the block, which has no byte after it.
            val b = rig(slots = 1, slotBytes = 100)
            a.queue(b.local, ByteArray(150))
            a.queue(b.local, ByteArray(100) { 7 })
            a.queue(b.local, ByteArray(101))
            a.queue(b.local, bytesOf(5))
            a.flush()
            val kept = ArrayList<List<Byte>>()
            // Each pass takes one slot; a cut datagram counts toward the pass, so a pass of cut ones answers Backlog or Got with none.
            while (b.inbox.truncatedCount < 2L || kept.size < 2) {
                when (val result = b.link.receive(b.inbox)) {
                    is ReceiveResult.Got -> kept += slotOf(b, result.count)
                    is ReceiveResult.Backlog -> kept += slotOf(b, result.count)
                    ReceiveResult.Empty -> b.awaitReadable()
                    is ReceiveResult.Refused -> error("refused ${result.refusal}")
                }
            }
            assertEquals(2L, b.inbox.truncatedCount)
            assertEquals(listOf(List(100) { 7.toByte() }, listOf<Byte>(5)), kept)
        }

    private fun slotOf(
        rig: LinkRig,
        count: Int,
    ): List<List<Byte>> =
        (0 until count)
            .map { i ->
                val view = rig.inbox.view(i)
                List(view.remaining()) { view.readByte() }
            }.also { rig.inbox.release() }

    @Test
    fun aFullPassOfSeveralSlotsKeepsEveryDatagramIntactIncludingTheLast() =
        tidy {
            val a = rig()
            val b = rig(slots = 3, slotBytes = 64)
            repeat(5) { a.queue(b.local, ByteArray(10 + it) { _ -> (it + 1).toByte() }) }
            a.flush()
            val got = b.receive(5)
            assertEquals((0 until 5).map { i -> List(10 + i) { (i + 1).toByte() } }, got.map { it.second })
        }

    @Test
    fun theLinkReportsWhereItIsBoundWhatTheSystemGrantedAndHowItWaits() =
        tidy {
            val opened = openOn(engine, specOf(loopback4(), buffers = SocketBufferSizes.Sized(64_000.bytes, 128_000.bytes)))
            rigs += LinkRig(opened)
            assertNotEquals(0, opened.local.port)
            val granted = assertIs<GrantedSocketBuffers.Granted>(opened.granted)
            assertTrue(granted.send.inWholeBytes > 0 && granted.receive.inWholeBytes > 0, "granted $granted")
            assertIs<LinkWaits.Channel>(opened.link.waits)
            assertSame(RoomWake.Signalled, opened.link.roomWake)
            val limit = opened.link.maxPayload(PeerKey.Unknown)
            assertTrue(limit.isKnown && limit.bytes.inWholeBytes >= 1000, "loopback carries at least a QUIC datagram: $limit")
        }

    @Test
    fun theChannelAWriteWaitWatchesIsWritableWhileTheSocketHasRoom() =
        tidy {
            val a = rig()
            val waits = a.link.waits as LinkWaits.Channel
            val selector = Selector.open()
            try {
                selectableOf(waits.channel).register(selector, SelectionKey.OP_WRITE)
                assertEquals(1, selector.select(30_000))
            } finally {
                selector.close()
            }
            assertTrue(!a.link.isSendBlocked)
        }

    @Test
    fun aLinkClosedFromAnotherThreadWhileTheLoopWaitsAnswersClosedAndNothingMore() =
        tidy {
            val a = rig()
            val closer =
                thread {
                    a.link.close()
                    a.wake()
                }
            a.awaitReadableOrWoken()
            closer.join()
            val received = a.link.receive(a.inbox)
            assertIs<ReceiveResult.Refused>(received)
            assertSame(DatagramRefusal.Closed, received.refusal)
            a.queue(a.local, bytesOf(1))
            val sent = a.link.send(a.outbox)
            assertSame(DatagramRefusal.Closed, assertIs<SendResult.Refused>(sent).refusal)
        }

    @Test
    fun aReopenedLinkKeepsItsAddressChangesItsEpochAndStillCarries() =
        tidy {
            val a = rig()
            val b = rig()
            val before = a.link.pathEpoch
            val firstChannel = (a.link.waits as LinkWaits.Channel).channel.channel()
            assertSame(Reopened.SameEndpoint, a.reopen())
            assertNotEquals(before, a.link.pathEpoch)
            val secondChannel = (a.link.waits as LinkWaits.Channel).channel.channel()
            assertTrue(firstChannel !== secondChannel && !firstChannel.isOpen && secondChannel.isOpen)
            a.queue(b.local, bytesOf(3))
            a.flush()
            assertEquals(a.local, b.receive(1)[0].first)
        }

    @Test
    fun anAddressInUseAUnpinnedNetworkAndASiblingPortAreEachRefusedByName() =
        tidy {
            val held = rig()
            assertSame(DatagramRefusal.Address.InUse, (engine.open(specOf(held.local)) as Opened.Refused).refusal)
            val pinned = engine.open(specOf(loopback4(), binding = NetworkBinding.Interface(1)))
            assertSame(DatagramRefusal.Pin.Unpinnable, (pinned as Opened.Refused).refusal)
            val beside = engine.open(specOf(loopback4(), share = PortShare.BesideWildcard))
            assertSame(DatagramRefusal.Unsupported, (beside as Opened.Refused).refusal)
        }

    private fun hasIpv6Loopback(): Boolean =
        NetworkInterface.getNetworkInterfaces().asSequence().any { nif ->
            nif.isLoopback && nif.inetAddresses.asSequence().any { it is java.net.Inet6Address && it.isLoopbackAddress }
        }
}
