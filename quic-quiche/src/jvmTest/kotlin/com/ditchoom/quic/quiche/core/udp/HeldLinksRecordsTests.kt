@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.buffer.Default
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.arrivedOn
import com.ditchoom.io.datagram.from
import com.ditchoom.io.datagram.truncated
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.quic.quiche.ReplySource
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.LeftWrites
import com.ditchoom.quic.quiche.link.BatchDoesNotFit
import com.ditchoom.quic.quiche.link.BatchNotEmpty
import com.ditchoom.quic.quiche.link.BesideLink
import com.ditchoom.quic.quiche.link.BoundLink
import com.ditchoom.quic.quiche.link.HeldLinks
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.quic.quiche.link.LinkNotHeld
import com.ditchoom.quic.quiche.sim.SimNetworkMonitor
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.network.AllowedRoutes
import com.ditchoom.transport.network.BindAnswer
import com.ditchoom.transport.network.SendRule
import com.ditchoom.udp.Opened
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [HeldLinks] against a link that does what the test scripts, in the order it scripts: what a link's receive fills reaches the batch as
 * slices of the one slab (no copy, no pool buffer), a coalescing link's already-cut datagrams and a gap left by a dropped one land in the
 * right slots, and what a send hands the link names the GSO groups the engine's send makes. The last two tests pin the link's receive and
 * send at 0 B per datagram.
 */
@OptIn(InternalIoApi::class)
class HeldLinksRecordsTests {
    private val peer = PeerKey.v4(4433, 0x7F000001L)
    private val peerPath = PeerKey.v4(4433, 0x7F000001L)
    private val strangerPath = PeerKey.v4(9, 0x08080808L)

    private fun io(
        link: ScriptedLink,
        unconnectedTo: PeerKey = PeerKey.Unknown,
    ): HeldLinks =
        HeldLinks(
            BoundLink(link, PeerKey.v4(50000, 0x7F000001L), SendRule.Always),
            LinkLedger(),
            { SocketProbe.Open },
            unconnectedTo = unconnectedTo,
        )

    private fun batch(): ReceiveBatch = ReceiveBatch(nativeBytes(SLOTS * DATAGRAM), BatchLimits(SLOTS, DATAGRAM))

    @Test
    fun aReadOfSeveralDatagramsReachesTheBatchAsSlicesOfItsOneBlockWithNoCopy() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        link.reads += Read(lengths = intArrayOf(100, 200, 300), firstByte = 10)
        val batch = batch()
        val io = io(link)
        assertIs<ReceiveResult.Got>(io.receive(SocketTicket.FIRST, batch))
        assertEquals(ReadRoom.Left, batch.room(), "a read that stopped short of the room found the socket empty")
        assertEquals(3, batch.count)
        for (i in 0 until 3) {
            assertEquals((i + 1) * 100, batch.lengthAt(i))
            assertEquals(10 + i, batch.bytesAt(i).byteAt(0), "datagram $i is not the one the link wrote in slot $i")
            assertEquals(peerPath, batch.fromAt(i))
        }
        val slot = link.slotBytesSeen
        assertEquals(
            slot.toLong(),
            batch.bytesAt(1).address - batch.bytesAt(0).address,
            "the slices are not slots of one block",
        )
        assertEquals(2L * slot, batch.bytesAt(2).address - batch.bytesAt(0).address)
    }

    @Test
    fun theSlabIsReusedByTheNextReadAfterTheBatchIsReleased() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        link.reads += Read(lengths = intArrayOf(10, 10), firstByte = 1)
        link.reads += Read(lengths = intArrayOf(10), firstByte = 50)
        val batch = batch()
        val io = io(link)
        io.receive(SocketTicket.FIRST, batch)
        val firstSlice = batch.bytesAt(0)
        assertEquals(1, firstSlice.byteAt(0))
        batch.release()
        io.receive(SocketTicket.FIRST, batch)
        assertTrue(batch.bytesAt(0) === firstSlice, "a second read made a new slice instead of reusing the slab's")
        assertEquals(50, batch.bytesAt(0).byteAt(0))
    }

    @Test
    fun aCoalescingLinksDatagramsAreHandedUpOneToASlotAndAGapLeftByADroppedOneKeepsEachInItsOwnSlot() {
        val link = ScriptedLink(LinkCapability(SendBatching.Segmented(SLOTS, 16), ReceiveBatching.Coalesced(SLOTS)))
        // The link cut one message into datagrams: slot 0, a datagram longer than a slot dropped (slot 1, no record), slot 2 and 3.
        link.reads +=
            Read(lengths = intArrayOf(1200, 0, 1200, 700), firstByte = 20, truncatedSlots = intArrayOf(1), backlog = true)
        val batch = batch()
        val io = io(link)
        assertIs<ReceiveResult.Backlog>(
            io.receive(SocketTicket.FIRST, batch),
            "a link that holds datagrams back must be read again before sleeping",
        )
        assertEquals(3, batch.count)
        assertEquals(1, batch.takeTruncated())
        assertEquals(listOf(1200, 1200, 700), (0 until 3).map { batch.lengthAt(it) })
        assertEquals(listOf(20, 22, 23), (0 until 3).map { batch.bytesAt(it).byteAt(0) }, "a datagram was read from the wrong slot")
    }

    @Test
    fun aFullReadIsFollowedByAnotherAndAnEmptyOneEndsThePass() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        link.reads += Read(lengths = IntArray(SLOTS) { 5 }, firstByte = 0)
        val batch = batch()
        val io = io(link)
        assertIs<ReceiveResult.Got>(io.receive(SocketTicket.FIRST, batch))
        assertEquals(ReadRoom.Used, batch.room())
        assertEquals(SLOTS, batch.count)
        batch.release()
        assertIs<ReceiveResult.Empty>(io.receive(SocketTicket.FIRST, batch))
    }

    @Test
    fun anUnconnectedLinkKeepsOnlyWhatItsPeerSent() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        val stranger = PeerKey.v4(9, 0x08080808L)
        link.reads += Read(lengths = intArrayOf(10, 10, 10), firstByte = 1, peers = arrayOf(peer, stranger, peer))
        val batch = batch()
        val io = io(link, unconnectedTo = peerPath)
        io.receive(SocketTicket.FIRST, batch)
        assertEquals(listOf(1, 3), (0 until batch.count).map { batch.bytesAt(it).byteAt(0) })
    }

    @Test
    fun aServersAnyPeerLinkKeepsEveryPeersDatagramsEachUnderItsOwnAddress() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        val stranger = PeerKey.v4(9, 0x08080808L)
        link.reads += Read(lengths = intArrayOf(10, 10, 10), firstByte = 1, peers = arrayOf(peer, stranger, peer))
        val batch = batch()
        val io = io(link)
        io.receive(SocketTicket.FIRST, batch)
        assertEquals(
            listOf(1, 2, 3),
            (0 until batch.count).map { batch.bytesAt(it).byteAt(0) },
            "a server dropped a peer's datagram",
        )
        assertEquals(listOf(peerPath, strangerPath, peerPath), (0 until batch.count).map { batch.fromAt(it) })
    }

    @Test
    fun aWildcardServersDatagramsReportTheAddressTheyWereSentToAndItsRepliesLeaveFromIt() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        val dialled = PeerKey.v4(4433, 0x0A000001L)
        val other = PeerKey.v4(4433, 0x0A000002L)
        link.reads +=
            Read(
                lengths = intArrayOf(10, 10, 10),
                firstByte = 1,
                arrivals = arrayOf(dialled, dialled, other),
            )
        val batch = batch()
        val io = io(link)
        io.receive(SocketTicket.FIRST, batch)
        assertEquals(dialled, batch.toAt(0))
        assertTrue(batch.toAt(1) === batch.toAt(0), "a run of datagrams to one address made a value each")
        assertEquals(0x0A000002L, batch.toAt(2).lo)
        // A reply names the address quiche recorded as its source, and each is cut into a group of its own where the sources differ.
        val sendLimits = BatchLimits(SLOTS, DATAGRAM)
        val replies = SendBatch(nativeBytes(SLOTS * DATAGRAM), sendLimits)
        val dialledPath = batch.toAt(0)
        val otherPath = batch.toAt(2)
        replies.commit(100, 0L, SendTarget.ServerReply(peerPath, ReplySource.Recorded(dialledPath)))
        replies.commit(100, 0L, SendTarget.ServerReply(peerPath, ReplySource.Recorded(otherPath)))
        replies.commit(100, 0L, SendTarget.ServerReply(peerPath, ReplySource.Undecodable))
        assertIs<BatchSent.All>(io.send(replies))
        assertEquals(listOf(dialled, other, PeerKey.Unknown), link.sends.flatten().map { it.source })
    }

    @Test
    fun aLinkThatTellsNoArrivalAddressReportsNone() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        link.reads += Read(lengths = intArrayOf(10), firstByte = 1)
        val batch = batch()
        io(link).receive(SocketTicket.FIRST, batch)
        assertSame(PeerKey.Unknown, batch.toAt(0))
    }

    @Test
    fun aServersRepliesAreNamedToTheirPeersOnTheOneLinkInTheOrderQuicheMadeThem() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.OneByOne))
        val io = io(link)
        val limits = BatchLimits(SLOTS, DATAGRAM)
        val batch = SendBatch(nativeBytes(SLOTS * DATAGRAM), limits)
        val stranger = PeerKey.v4(9, 0x08080808L)
        val to = listOf(peerPath, strangerPath, strangerPath, peerPath)
        for (path in to) batch.commit(100, 0L, SendTarget.ServerReply(path, ReplySource.Undecodable))
        assertIs<BatchSent.All>(io.send(batch))
        // Each record names its own peer, whatever the runs the link was handed.
        assertEquals(listOf(peer, stranger, stranger, peer), link.sends.flatten().map { it.target })
    }

    @Test
    fun aMoveIsTwoLinksAndTheOldOneIsReadUntilItIsClosedWhateverTheOrderOfSendsAndReads() {
        val old = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        val new = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        val moved =
            HeldLinks(
                BoundLink(old, PeerKey.v4(50000, 0x7F000001L), SendRule.Always),
                LinkLedger(),
                { SocketProbe.Open },
                { _, _ -> BesideLink.Made(BoundLink(new, PeerKey.v4(50001, 0x7F000001L), SendRule.Always), peerPath) },
            )
        val second = SocketTicket(1)
        assertIs<com.ditchoom.quic.quiche.core.udp.Beside.Opened>(moved.open(second, peerPath, SocketPin.Default))
        // While the second one is probed: datagrams for its ticket leave its link, the carrying one's the old link, and each is read apart.
        assertIs<BatchSent.All>(moved.send(ticketed(listOf(second, SocketTicket.FIRST))))
        assertEquals(1, new.sends.size)
        assertEquals(1, old.sends.size)
        new.reads += Read(lengths = intArrayOf(7), firstByte = 70)
        val probed = batch()
        assertIs<ReceiveResult.Got>(moved.receive(second, probed))
        assertEquals(70, probed.bytesAt(0).byteAt(0))
        probed.release()
        moved.carry(second, LeftWrites.Never)
        // The old link is left, not closed: the server's data still on its way there is read, and nothing is written to it.
        assertEquals(0, old.closes)
        assertIs<BatchSent.All>(moved.send(ticketed(listOf(second, SocketTicket.FIRST))))
        assertEquals(2, new.sends.size, "the promoted link did not take its ticket's datagram")
        assertEquals(1, old.sends.size, "a datagram was written to the left link")
        old.reads += Read(lengths = intArrayOf(9), firstByte = 90)
        val left = batch()
        assertIs<ReceiveResult.Got>(moved.receive(SocketTicket.FIRST, left))
        assertEquals(90, left.bytesAt(0).byteAt(0))
        left.release()
        assertEquals(0, old.closes, "the left link was closed before the move said the server had switched")
        // Only the move's own event closes it.
        moved.close(SocketTicket.FIRST)
        assertEquals(1, old.closes)
        assertEquals(0, new.closes)
        assertIs<ReceiveResult.Empty>(moved.receive(SocketTicket.FIRST, batch()))
        // Nothing goes by the closed one's ticket any more, and least of all the socket that carries now.
        assertEquals(SocketTicket.FIRST.value, assertFailsWith<LinkNotHeld> { moved.waitsOf(SocketTicket.FIRST) }.ticket)
        assertSame(new.waits, moved.waitsOf(second))
    }

    /** A path that stays open keeps its socket: both links take what is for their ticket, there and back, until the kept one is closed. */
    @Test
    fun aLinkLeftOpenIsWrittenAndReadAndCarriesAgain() {
        val old = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        val new = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        val moved =
            HeldLinks(
                BoundLink(old, PeerKey.v4(50000, 0x7F000001L), SendRule.Always),
                LinkLedger(),
                { SocketProbe.Open },
                { _, _ -> BesideLink.Made(BoundLink(new, PeerKey.v4(50001, 0x7F000001L), SendRule.Always), peerPath) },
            )
        val second = SocketTicket(1)
        assertIs<com.ditchoom.quic.quiche.core.udp.Beside.Opened>(moved.open(second, peerPath, SocketPin.Default))
        for ((round, carries) in listOf(second, SocketTicket.FIRST, second).withIndex()) {
            moved.carry(carries, LeftWrites.BestEffort)
            assertSame(if (carries == second) new.waits else old.waits, moved.carryingWaits())
            assertIs<BatchSent.All>(moved.send(ticketed(listOf(second, SocketTicket.FIRST))))
            assertEquals(listOf(round + 1, round + 1), listOf(new.sends.size, old.sends.size), "round $round")
        }
        assertEquals(listOf(0, 0), listOf(new.closes, old.closes))
        moved.close(SocketTicket.FIRST)
        assertEquals(listOf(0, 1), listOf(new.closes, old.closes))
    }

    /**
     * A datagram in the middle of a run refused for an earlier one: the link sent those behind it, so it takes the place of the run's last
     * and is what the answer says is left, with its own bytes, length, target and time of writing.
     */
    @Test
    fun aDatagramOfARunRefusedForAnEarlierOneIsTheOneThatIsLeft() {
        for (told in listOf(DatagramRefusal.PeerRefusal.Unreachable.Port, DatagramRefusal.PeerRefusal.Unreachable.Protocol)) {
            val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.OneByOne))
            val batch = SendBatch(nativeBytes(SLOTS * DATAGRAM), BatchLimits(SLOTS, DATAGRAM))
            for (n in 0 until 4) {
                for (at in 0 until 100 + n) batch.storage.putByte(batch.nextOffset() + at, (n + 1).toByte())
                batch.commit(100 + n, 1_000L + n, SendTarget.ConnectedPeer)
            }
            val lastTag = batch.tagOf(3)
            link.outcomes += listOf(RecordOutcome.Sent, RecordOutcome.Refused(told))
            val left = assertIs<BatchSent.UpTo>(io(link).send(batch))
            assertEquals(3, left.taken)
            assertSame(told, left.why)
            assertEquals(listOf(100, 103, 102), (0 until 3).map(batch::lengthOf), "the lengths of what was sent")
            assertEquals(lastTag, batch.tagOf(1), "the run's last, which was sent, is told by its tag")
            batch.took(left.taken)
            assertEquals(1, batch.pending)
            assertEquals(101, batch.lengthOf(0))
            assertEquals(1_001L, batch.writtenOf(0))
            assertEquals(
                setOf(2),
                (0 until 101).map { batch.storage.byteAt(batch.offsetOf(0) + it) }.toSet(),
                "the bytes of the refused one",
            )
        }
    }

    /** The run ends on a full socket: the refused one is what is left before those that wait. */
    @Test
    fun aDatagramRefusedForAnEarlierOneBeforeAFullSocketIsLeftFirst() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.OneByOne))
        val batch = sendBatch(100, 101, 102, 103)
        link.outcomes +=
            listOf(RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Port), RecordOutcome.Sent, RecordOutcome.WouldBlock)
        val left = assertIs<BatchSent.UpTo>(io(link).send(batch))
        assertEquals(1, left.taken)
        assertSame(DatagramRefusal.PeerRefusal.Unreachable.Port, left.why)
        batch.took(left.taken)
        assertEquals(listOf(100, 102, 103), (0 until batch.pending).map(batch::lengthOf))
    }

    /** A probe on a second socket refused for an earlier datagram is offered once more, never a third time. */
    @Test
    fun aProbeBesideTheCarryingLinkRefusedForAnEarlierDatagramIsOfferedOnceMore() {
        val capability = LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS))
        val new = ScriptedLink(capability)
        val local = PeerKey.v4(50000, 0x7F000001L)
        val moving =
            HeldLinks(
                BoundLink(ScriptedLink(capability), local, SendRule.Always),
                LinkLedger(),
                { SocketProbe.Open },
                { _, _ -> BesideLink.Made(BoundLink(new, local, SendRule.Always), peerPath) },
            )
        val second = SocketTicket(1)
        moving.open(second, peerPath, SocketPin.Default)
        val port = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Port)
        new.outcomes += port
        assertIs<BatchSent.All>(moving.send(ticketed(listOf(second))))
        assertEquals(2, new.sendCalls, "the probe was lost")
        new.outcomes += listOf(port, port)
        assertIs<BatchSent.All>(moving.send(ticketed(listOf(second))))
        assertEquals(4, new.sendCalls)
        new.outcomes += RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Host)
        assertIs<BatchSent.All>(moving.send(ticketed(listOf(second))))
        assertEquals(5, new.sendCalls, "a refusal of its own is final")
    }

    /**
     * A socket on a network of its own choice sends nothing while a VPN is up, whether it carries or is probed, and what it was given counts as sent, as on a dead path:
     * nothing waits for it and nothing ends. Once the VPN is off it sends again, and asking costs no memory.
     */
    @Test
    fun whatMayNotGoAroundAVpnIsDroppedWhileThereIsOne() {
        val device = SimNetworkMonitor.on(NetworkId.Link(NetworkKind.Wifi, 1L))
        val routes = AllowedRoutes(AllowedNetworks.All, AroundVpn.Never, Dialed.Target(Dial("192.0.2.1", 443)), device)
        // On a desktop no network has a pin of its own, so a named interface stands for the radio's network here.
        val rule = routes.sendsOn(assertIs<BindAnswer.By>(routes.on(NetworkPin.Interface(2))).binding)
        val capability = LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS))
        val carries = ScriptedLink(capability)
        val probed = ScriptedLink(capability)
        val local = PeerKey.v4(50000, 0x7F000001L)
        val links =
            HeldLinks(
                BoundLink(carries, local, rule),
                LinkLedger(),
                { SocketProbe.Open },
                { _, _ -> BesideLink.Made(BoundLink(probed, local, rule), peerPath) },
            )
        val second = SocketTicket(1)
        links.open(second, peerPath, SocketPin.Default)
        val both = listOf(SocketTicket.FIRST, second, SocketTicket.FIRST)

        fun calls() = carries.sendCalls to probed.sendCalls
        assertIs<BatchSent.All>(links.send(ticketed(both)))
        val before = calls()
        assertTrue(before.first > 0 && before.second == 1)
        device.set(NetworkState.Routable(NetworkId.Link(NetworkKind.Vpn(setOf(NetworkKind.Wifi)), 9L), InternetAccess.Unobserved))
        assertIs<BatchSent.All>(links.send(ticketed(both)))
        assertEquals(before, calls(), "it went around the VPN")
        val dropped = ticketed(both)
        assertEquals(0L, measured { links.send(dropped) }, "a send that is held allocated")
        device.set(NetworkState.Routable(NetworkId.Link(NetworkKind.Wifi, 1L), InternetAccess.Unobserved))
        assertIs<BatchSent.All>(links.send(ticketed(both)))
        assertEquals(before.first * 2 to 2, calls())
    }

    /** A second socket that says it is closed is told once it is read empty, so its slot is free for the next one. */
    @Test
    fun aSecondSocketThatEndedIsReadEmptyAndThenToldAsClosed() {
        val capability = LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS))
        val new = ScriptedLink(capability)
        var probe = SocketProbe.Open
        val local = PeerKey.v4(50000, 0x7F000001L)
        val moving =
            HeldLinks(
                BoundLink(ScriptedLink(capability), local, SendRule.Always),
                LinkLedger(),
                { link -> if (link === new) probe else SocketProbe.Open },
                { _, _ -> BesideLink.Made(BoundLink(new, local, SendRule.Always), peerPath) },
            )
        moving.open(SocketTicket(1), peerPath, SocketPin.Default)
        assertIs<ReceiveResult.Empty>(moving.receive(SocketTicket(1), batch()))
        new.reads += Read(lengths = intArrayOf(7), firstByte = 70)
        probe = SocketProbe.Closed
        val last = batch()
        assertIs<ReceiveResult.Got>(moving.receive(SocketTicket(1), last))
        last.release()
        assertSame(DatagramRefusal.LinkRefusal.Closed, assertIs<ReceiveResult.Refused>(moving.receive(SocketTicket(1), batch())).refusal)
    }

    /** A batch of one datagram for each of [tickets], in order, to the connection's peer. */
    private fun ticketed(tickets: List<SocketTicket>): SendBatch {
        val limits = BatchLimits(SLOTS, DATAGRAM)
        val batch = SendBatch(nativeBytes(SLOTS * DATAGRAM), limits)
        for (ticket in tickets) batch.commit(100, 0L, SendTarget.ConnectedPeer, ticket)
        return batch
    }

    @Test
    fun aSegmentedLinkIsToldWhichGroupEachDatagramIsCutIn() {
        val link = ScriptedLink(LinkCapability(SendBatching.Segmented(SLOTS, 4), ReceiveBatching.OneByOne))
        val io = io(link)
        // [1200 1200 700] a shorter one ends its group; [900 900] and a longer one starts the next; [1000 1000 400].
        assertIs<BatchSent.All>(io.send(sendBatch(1200, 1200, 700, 900, 900, 1000, 1000, 400)))
        assertEquals(listOf(1200, 1200, 700, 900, 900, 1000, 1000, 400), link.sends.single().map { it.length })
        assertEquals(listOf(1200, 1200, 1200, 900, 900, 1000, 1000, 1000), link.sends.single().map { it.segmentSize })
    }

    @Test
    fun aGroupHoldsNoMoreDatagramsThanTheKernelCutsInOneMessage() {
        val link = ScriptedLink(LinkCapability(SendBatching.Segmented(SLOTS, 2), ReceiveBatching.OneByOne))
        val io = io(link)
        // Two to a group: [1200 1000] ends at the shorter; [1000 1000] is full; the 900 starts [900 800].
        assertIs<BatchSent.All>(io.send(sendBatch(1200, 1000, 1000, 1000, 900, 800)))
        assertEquals(listOf(1200, 1200, 1000, 1000, 900, 900), link.sends.single().map { it.segmentSize })
    }

    @Test
    fun aLinkWithNoSegmentsIsToldEachDatagramsOwnSize() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.OneByOne))
        val io = io(link)
        assertIs<BatchSent.All>(io.send(sendBatch(1200, 1200, 700)))
        assertEquals(listOf(1200, 1200, 700), link.sends.single().map { it.segmentSize })
    }

    @Test
    fun aGroupEndsAtTheKernelsByteLimit() {
        val link = ScriptedLink(LinkCapability(SendBatching.Segmented(SLOTS, 64), ReceiveBatching.OneByOne))
        val io = io(link)
        // Seven of 9000 are 63000 bytes, within the 65000 a message carries; an eighth, though shorter, would make 72000 and starts a group.
        assertIs<BatchSent.All>(io.send(sendBatch(9000, 9000, 9000, 9000, 9000, 9000, 9000, 8000, datagram = 9000)))
        assertEquals(listOf(9000, 9000, 9000, 9000, 9000, 9000, 9000, 8000), link.sends.single().map { it.segmentSize })
    }

    @Test
    fun aBurstIsReceivedInAtMostOneLinkCallPerBatchOfDatagrams() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        val burst = SLOTS * 2 + SLOTS / 2
        assertEquals(burst, readBurst(link, burst))
        assertCallsWithin(link.receiveCalls, burst, SLOTS, "receive")
    }

    @Test
    fun aBurstIsSentInAtMostOneLinkCallPerBatchOfDatagramsAndASegmentedRunIsOneCall() {
        val multi = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.OneByOne))
        val burst = SLOTS * 2 + SLOTS / 2
        assertIs<BatchSent.All>(io(multi).send(sendBatch(*IntArray(burst) { 1200 })))
        assertCallsWithin(multi.sendCalls, burst, SLOTS, "send")
        val segmented = ScriptedLink(LinkCapability(SendBatching.Segmented(SLOTS, 16), ReceiveBatching.OneByOne))
        assertIs<BatchSent.All>(io(segmented).send(sendBatch(*IntArray(SLOTS) { 1200 })))
        assertEquals(1, segmented.sendCalls, "a run of equal-size datagrams to one peer is one call")
    }

    /** The red proof: a link that moves one datagram per call (what the first pass did) fails the same gate. */
    @Test
    fun aLinkThatReceivesOneDatagramPerCallFailsTheGate() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.OneByOne))
        val burst = SLOTS * 2 + SLOTS / 2
        assertEquals(burst, readBurst(link, burst))
        assertFailsWith<AssertionError> { assertCallsWithin(link.receiveCalls, burst, SLOTS, "receive") }
    }

    /** The loop's read protocol over a link holding [burst] datagrams: reads until one stops short or finds nothing; the datagrams delivered. */
    private fun readBurst(
        link: ScriptedLink,
        burst: Int,
    ): Int {
        link.queued = burst
        val io = io(link)
        val batch = batch()
        var delivered = 0
        while (true) {
            val result = io.receive(SocketTicket.FIRST, batch)
            delivered += batch.count
            val room = batch.room()
            batch.release()
            if (result is ReceiveResult.Empty || room == ReadRoom.Left) return delivered
        }
    }

    private fun assertCallsWithin(
        calls: Int,
        datagrams: Int,
        batch: Int,
        what: String,
    ) = assertTrue(calls <= (datagrams + batch - 1) / batch, "$what took $calls link calls for $datagrams datagrams at $batch a call")

    @Test
    fun theLinkLaneReceivesAtZeroBytesPerDatagram() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)), record = false)
        link.steady = Read(lengths = IntArray(SLOTS) { 1200 }, firstByte = 0)
        val batch = batch()
        val io = io(link)
        val bytes =
            measured {
                io.receive(SocketTicket.FIRST, batch)
                batch.release()
            }
        assertEquals(0L, bytes, "a receive of $SLOTS datagrams allocated")
    }

    @Test
    fun theLinkLaneSendsAtZeroBytesPerDatagram() {
        val link = ScriptedLink(LinkCapability(SendBatching.Segmented(SLOTS, 16), ReceiveBatching.OneByOne), record = false)
        val io = io(link)
        val batch = sendBatch(*IntArray(SLOTS) { 1200 })
        var refill = batch
        val bytes =
            measured {
                refill = sendBatch(refill)
                io.send(refill)
            }
        assertEquals(0L, bytes, "a send of $SLOTS datagrams allocated")
    }

    // ---------------------------------------------------------------------------------------------------------------- helpers

    /** The least bytes this thread allocated over a window of [PER_ROUND] runs of [one], after warm-up. */
    private fun measured(one: () -> Unit): Long {
        repeat(WARM_UP) { one() }
        val smallest = AllocationWindows.smallestOf { repeat(PER_ROUND) { one() } }
        println("[link lane] $PER_ROUND runs of $SLOTS datagrams: smallest of ${AllocationWindows.WINDOWS} windows $smallest B")
        return smallest
    }

    /** A batch holding one datagram of each of [sizes] bytes, to [peer]. */
    private fun sendBatch(
        vararg sizes: Int,
        datagram: Int = DATAGRAM,
    ): SendBatch {
        val limits = BatchLimits(maxOf(sizes.size, SLOTS), datagram)
        val batch = SendBatch(nativeBytes(limits.maxDatagrams * datagram), limits)
        for (size in sizes) batch.commit(size, 0L, SendTarget.ConnectedPeer)
        return batch
    }

    /** [batch] emptied and filled again with the same datagram count of the same size, without allocating one. */
    private fun sendBatch(batch: SendBatch): SendBatch {
        val n = batch.pending
        batch.took(n)
        repeat(n) { batch.commit(1200, 0L, SendTarget.ConnectedPeer) }
        return batch
    }

    @Test
    fun aReadIntoABatchStillHoldingTheLastReadsDatagramsBreachesWithTheCountItHeld() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        link.reads += Read(lengths = intArrayOf(100, 200), firstByte = 1)
        val batch = batch()
        val io = io(link)
        io.receive(SocketTicket.FIRST, batch)
        val breach = assertFailsWith<BatchNotEmpty> { io.receive(SocketTicket.FIRST, batch) }
        assertEquals(2, breach.held)
    }

    @Test
    fun aBatchThatDoesNotFitItsMemoryBreachesWithTheSizesThatBrokeIt() {
        val tooMany = assertFailsWith<BatchDoesNotFit> { ReceiveBatch(nativeBytes(2 * DATAGRAM), BatchLimits(3, DATAGRAM)) }
        assertEquals(Triple(3, DATAGRAM, 2 * DATAGRAM), Triple(tooMany.slots, tooMany.slotBytes, tooMany.capacity))
        val noSlot = assertFailsWith<BatchDoesNotFit> { ReceiveBatch(nativeBytes(DATAGRAM), BatchLimits(0, DATAGRAM)) }
        assertEquals(0, noSlot.slots)
    }

    private companion object {
        const val SLOTS = 8
        const val DATAGRAM = 1500
        const val WARM_UP = 20_000
        const val PER_ROUND = 1_000
    }
}

/** What a scripted receive does: the datagrams it fills by slot (a zero length leaves a slot unfilled), who sent them, and what it says after. */
private class Read(
    val lengths: IntArray,
    val firstByte: Int,
    val peers: Array<PeerKey>? = null,
    /** The local address each datagram was sent to, where the link tells. */
    val arrivals: Array<PeerKey>? = null,
    /** Slots the link found a datagram longer than the slot in. */
    val truncatedSlots: IntArray = IntArray(0),
    val backlog: Boolean = false,
)

private class Sent(
    val offset: Int,
    val length: Int,
    val segmentSize: Int,
    val target: PeerKey,
    val source: PeerKey,
)

/** A link that serves the reads a test scripted, in order, and records the records of each send. */
@OptIn(InternalIoApi::class)
private class ScriptedLink(
    override var capability: LinkCapability,
    private val record: Boolean = true,
) : DatagramLink {
    override val info = LinkInfo.Nothing
    val reads = ArrayDeque<Read>()

    /** Served on every receive, once [reads] is empty. */
    var steady: Read? = null
    val sends = ArrayList<List<Sent>>()
    var slotBytesSeen = 0

    /** Datagrams waiting in the link: each receive takes as many as it has room for. */
    var queued = 0
    var receiveCalls = 0
        private set
    var sendCalls = 0
        private set
    private val peer = PeerKey.v4(4433, 0x7F000001L)
    private val got = Array(MAX) { ReceiveResult.Got(it) }
    private val backlogged = Array(MAX) { ReceiveResult.Backlog(it) }
    private val took = Array(MAX) { SendResult.Took(it) }

    override val waits: LinkWaits = LinkWaits.Readiness(-1)

    override fun maxPayload(peer: PeerKey): PayloadLimit = PayloadLimit.of(1472)

    override fun receive(into: ReceiveRecords): ReceiveResult {
        slotBytesSeen = into.slotBytes
        receiveCalls++
        if (queued > 0) {
            val taken = minOf(queued, into.capacity)
            queued -= taken
            for (slot in 0 until taken) {
                into.memory[slot * into.slotBytes] = slot.toByte()
                into.fill(slot, slot * into.slotBytes, 100)
                into.from(slot, peer)
            }
            return got[taken]
        }
        val read = reads.removeFirstOrNull() ?: steady ?: return ReceiveResult.Empty
        var filled = 0
        var cut = 0
        for (slot in read.lengths.indices) {
            if (slot >= into.capacity) break
            if (slot in read.truncatedSlots) {
                into.truncated(PeerKey.v4(4433, 0x7F000001L))
                cut++
                continue
            }
            val length = read.lengths[slot]
            if (length == 0) continue
            into.memory[slot * into.slotBytes] = (read.firstByte + slot).toByte()
            into.fill(filled, slot * into.slotBytes, length)
            into.from(filled, read.peers?.get(slot) ?: peer)
            read.arrivals?.get(slot)?.let { into.arrivedOn(filled, it) }
            filled++
        }
        if (filled + cut == 0) return ReceiveResult.Empty
        return if (read.backlog) backlogged[filled] else got[filled]
    }

    /** What becomes of each record offered, in order; each is sent once these are used up. */
    val outcomes = ArrayDeque<RecordOutcome>()

    override fun send(records: SendRecords): SendResult {
        sendCalls++
        if (record) {
            val seen = ArrayList<Sent>()
            for (i in 0 until records.count) {
                seen +=
                    Sent(records.offset(i), records.length(i), records.segmentSize(i), records.target(i), records.source(i))
            }
            sends += seen
        }
        for (i in 0 until records.count) {
            val outcome = outcomes.removeFirstOrNull() ?: RecordOutcome.Sent
            records.settle(i, outcome)
            if (outcome is RecordOutcome.WouldBlock) return took[i]
        }
        return took[records.count]
    }

    override fun forget(peer: PeerKey) = Unit

    var closes = 0
        private set

    override fun close(): LinkClosed {
        closes++
        return LinkClosed.Closed
    }

    private companion object {
        const val MAX = 128
    }
}
