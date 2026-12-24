@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.GrantedSocketBuffers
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
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.ReplySource
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.loop.SlabMade
import com.ditchoom.quic.quiche.core.loop.SlabSource
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.link.BatchNotEmpty
import com.ditchoom.quic.quiche.link.BesideLink
import com.ditchoom.quic.quiche.link.LinkBatchIo
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.quic.quiche.link.LinkRefused
import com.ditchoom.quic.quiche.link.ReceiveSlab
import com.ditchoom.quic.quiche.link.SlabDoesNotFit
import com.ditchoom.quic.quiche.link.SlabSourceStopped
import com.ditchoom.quic.quiche.link.udpErrorOf
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.udp.Beside
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkGroups
import com.ditchoom.udp.LinkPaths
import com.ditchoom.udp.Opened
import com.ditchoom.udp.Reopened
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [LinkBatchIo] against a link that does what the test scripts, in the order it scripts: what a link's receive fills reaches the batch as
 * slices of the one slab (no copy, no pool buffer), a coalescing link's already-cut datagrams and a gap left by a dropped one land in the
 * right slots, and what a send hands the link names the GSO groups the engine's send makes. The last two tests pin the link's receive and
 * send at 0 B per datagram.
 */
@OptIn(InternalIoApi::class, InternalDatagramLoopApi::class)
class LinkBatchIoSlabTests {
    private val peer = PeerKey.v4(4433, 0x7F000001L)
    private val peerPath = PathKey(family = 4, port = 4433, hi = 0L, lo = 0x7F000001L)
    private val strangerPath = PathKey(family = 4, port = 9, hi = 0L, lo = 0x08080808L)
    private val slab = ReceiveSlab(nativeBytes(SLOTS * DATAGRAM), SLOTS, DATAGRAM)

    private fun io(
        link: ScriptedLink,
        unconnectedTo: PathKey? = null,
    ): LinkBatchIo =
        LinkBatchIo(
            Opened.Link(link, NoPaths, LinkGroups.None, PeerKey.v4(50000, 0x7F000001L), GrantedSocketBuffers.NotReported),
            { _, _, _ -> BesideLink.Unsupported },
            { SocketProbe.Open },
            slab,
            unconnectedTo,
            ledger = LinkLedger(),
        )

    private fun batch(): ReceiveBatch =
        ReceiveBatch(
            FixedPool(SLOTS) {
                ReceiveBuffer(it, nativeBytes(DATAGRAM))
            },
            BatchLimits(SLOTS, DATAGRAM),
        )

    @Test
    fun aReadOfSeveralDatagramsReachesTheBatchAsSlicesOfTheOneSlabWithNoCopyAndNoPoolBuffer() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        link.reads += Read(lengths = intArrayOf(100, 200, 300), firstByte = 10)
        val batch = batch()
        val pool = batchPool(batch)
        val io = io(link)
        assertIs<ReceiveBatchResult.GotLast>(io.receive(batch), "a read that stopped short of the room found the socket empty")
        assertEquals(3, batch.count)
        for (i in 0 until 3) {
            assertEquals((i + 1) * 100, batch.lengthAt(i))
            assertEquals(10 + i, batch.bufferAt(i).bytes.byteAt(0), "datagram $i is not the one the link wrote in slot $i")
            assertEquals(peerPath, batch.fromAt(i))
        }
        val slot = link.slotBytesSeen
        assertEquals(
            slot.toLong(),
            batch.bufferAt(1).bytes.address - batch.bufferAt(0).bytes.address,
            "the slices are not slots of one block",
        )
        assertEquals(2L * slot, batch.bufferAt(2).bytes.address - batch.bufferAt(0).bytes.address)
        batch.release()
        assertEquals(SLOTS, drained(pool), "a slice went into the loop's pool, or a pool buffer was lost")
    }

    @Test
    fun theSlabIsReusedByTheNextReadAfterTheBatchIsReleased() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        link.reads += Read(lengths = intArrayOf(10, 10), firstByte = 1)
        link.reads += Read(lengths = intArrayOf(10), firstByte = 50)
        val batch = batch()
        val io = io(link)
        io.receive(batch)
        val firstSlice = batch.bufferAt(0)
        assertEquals(1, firstSlice.bytes.byteAt(0))
        batch.release()
        io.receive(batch)
        assertTrue(batch.bufferAt(0) === firstSlice, "a second read made a new slice instead of reusing the slab's")
        assertEquals(50, batch.bufferAt(0).bytes.byteAt(0))
    }

    @Test
    fun aCoalescingLinksDatagramsAreHandedUpOneToASlotAndAGapLeftByADroppedOneKeepsEachInItsOwnSlot() {
        val link = ScriptedLink(LinkCapability(SendBatching.Segmented(SLOTS, 16), ReceiveBatching.Coalesced(SLOTS)))
        // The link cut one message into datagrams: slot 0, a datagram longer than a slot dropped (slot 1, no record), slot 2 and 3.
        link.reads +=
            Read(lengths = intArrayOf(1200, 0, 1200, 700), firstByte = 20, truncatedSlots = intArrayOf(1), backlog = true)
        val batch = batch()
        val io = io(link)
        assertIs<ReceiveBatchResult.GotWithBacklog>(
            io.receive(batch),
            "a link that holds datagrams back must be read again before sleeping",
        )
        assertEquals(3, batch.count)
        assertEquals(1, batch.takeTruncated())
        assertEquals(listOf(1200, 1200, 700), (0 until 3).map { batch.lengthAt(it) })
        assertEquals(listOf(20, 22, 23), (0 until 3).map { batch.bufferAt(it).bytes.byteAt(0) }, "a datagram was read from the wrong slot")
        val capability = io.capability
        assertIs<BatchCapability.Segmented>(capability)
        assertIs<Gro>(capability.receive)
        assertEquals(Gro.On, capability.receive)
        assertEquals(16, assertIs<Gso.On>(capability.send).maxSegments)
    }

    @Test
    fun aFullReadIsFollowedByAnotherAndAnEmptyOneEndsThePass() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        link.reads += Read(lengths = IntArray(SLOTS) { 5 }, firstByte = 0)
        val batch = batch()
        val io = io(link)
        assertIs<ReceiveBatchResult.Got>(io.receive(batch))
        assertEquals(SLOTS, batch.count)
        batch.release()
        assertIs<ReceiveBatchResult.Nothing>(io.receive(batch))
    }

    @Test
    fun anUnconnectedLinkKeepsOnlyWhatItsPeerSent() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        val stranger = PeerKey.v4(9, 0x08080808L)
        link.reads += Read(lengths = intArrayOf(10, 10, 10), firstByte = 1, peers = arrayOf(peer, stranger, peer))
        val batch = batch()
        val io = io(link, unconnectedTo = peerPath)
        io.receive(batch)
        assertEquals(listOf(1, 3), (0 until batch.count).map { batch.bufferAt(it).bytes.byteAt(0) })
    }

    @Test
    fun aServersAnyPeerLinkKeepsEveryPeersDatagramsEachUnderItsOwnAddress() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        val stranger = PeerKey.v4(9, 0x08080808L)
        link.reads += Read(lengths = intArrayOf(10, 10, 10), firstByte = 1, peers = arrayOf(peer, stranger, peer))
        val batch = batch()
        val io = io(link, unconnectedTo = null)
        io.receive(batch)
        assertEquals(
            listOf(1, 2, 3),
            (0 until batch.count).map { batch.bufferAt(it).bytes.byteAt(0) },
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
        val io = io(link, unconnectedTo = null)
        io.receive(batch)
        val first = assertIs<ArrivedOn.At>(batch.toAt(0))
        assertEquals(PathKey(family = 4, port = 4433, hi = 0L, lo = 0x0A000001L), first.local)
        assertTrue(batch.toAt(1) === batch.toAt(0), "a run of datagrams to one address made a value each")
        assertEquals(0x0A000002L, assertIs<ArrivedOn.At>(batch.toAt(2)).local.lo)
        // A reply names the address quiche recorded as its source, and each is cut into a group of its own where the sources differ.
        val sendLimits = BatchLimits(SLOTS, DATAGRAM)
        val replies = SendBatch(nativeBytes(SLOTS * DATAGRAM), sendLimits)
        val dialledPath = first.local
        val otherPath = assertIs<ArrivedOn.At>(batch.toAt(2)).local
        replies.commit(100, 0L, SendTarget.ServerReply(peerPath, ReplySource.Recorded(dialledPath)))
        replies.commit(100, 0L, SendTarget.ServerReply(peerPath, ReplySource.Recorded(otherPath)))
        replies.commit(100, 0L, SendTarget.ServerReply(peerPath, ReplySource.Undecodable))
        assertIs<SendBatchResult.AllTaken>(io.send(replies))
        assertEquals(listOf(dialled, other, PeerKey.Unknown), link.sends.flatten().map { it.source })
    }

    @Test
    fun aLinkThatTellsNoArrivalAddressReportsNone() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        link.reads += Read(lengths = intArrayOf(10), firstByte = 1)
        val batch = batch()
        io(link).receive(batch)
        assertIs<ArrivedOn.Unreported>(batch.toAt(0))
    }

    @Test
    fun aServersRepliesAreNamedToTheirPeersOnTheOneLinkInTheOrderQuicheMadeThem() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.OneByOne))
        val io = io(link, unconnectedTo = null)
        val limits = BatchLimits(SLOTS, DATAGRAM)
        val batch = SendBatch(nativeBytes(SLOTS * DATAGRAM), limits)
        val stranger = PeerKey.v4(9, 0x08080808L)
        val to = listOf(peerPath, strangerPath, strangerPath, peerPath)
        for (path in to) batch.commit(100, 0L, SendTarget.ServerReply(path, ReplySource.Undecodable))
        assertIs<SendBatchResult.AllTaken>(io.send(batch))
        // Each record names its own peer, whatever the runs the link was handed.
        assertEquals(listOf(peer, stranger, stranger, peer), link.sends.flatten().map { it.target })
    }

    @Test
    fun aMoveIsTwoLinksAndTheOldOneIsReadUntilItIsClosedWhateverTheOrderOfSendsAndReads() {
        val old = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        val new = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        val moved =
            LinkBatchIo(
                Opened.Link(old, NoPaths, LinkGroups.None, PeerKey.v4(50000, 0x7F000001L), GrantedSocketBuffers.NotReported),
                {
                    _,
                    _,
                    _,
                    ->
                    BesideLink.Made(
                        Opened.Link(new, NoPaths, LinkGroups.None, PeerKey.v4(50001, 0x7F000001L), GrantedSocketBuffers.NotReported),
                        peerPath,
                    )
                },
                { SocketProbe.Open },
                slab,
                ledger = LinkLedger(),
            )
        val second = SocketTicket(1)
        assertIs<com.ditchoom.quic.quiche.core.udp.Beside.Opened>(moved.openBeside(peerPath, second, SocketPin.Default))
        // While the second one is probed: datagrams for its ticket leave its link, the carrying one's the old link, and each is read apart.
        assertIs<SendBatchResult.AllTaken>(moved.send(ticketed(listOf(second, SocketTicket.FIRST))))
        assertEquals(1, new.sends.size)
        assertEquals(1, old.sends.size)
        new.reads += Read(lengths = intArrayOf(7), firstByte = 70)
        val probed = batch()
        assertIs<ReceiveBatchResult.GotLast>(moved.receiveSecond(probed))
        assertEquals(70, probed.bufferAt(0).bytes.byteAt(0))
        probed.release()
        moved.promote()
        // The old link is left, not closed: the server's data still on its way there is read, and nothing is written to it.
        assertEquals(0, old.closes)
        assertIs<SendBatchResult.AllTaken>(moved.send(ticketed(listOf(second, SocketTicket.FIRST))))
        assertEquals(2, new.sends.size, "the promoted link did not take its ticket's datagram")
        assertEquals(1, old.sends.size, "a datagram was written to the left link")
        old.reads += Read(lengths = intArrayOf(9), firstByte = 90)
        val left = batch()
        assertIs<ReceiveBatchResult.GotLast>(moved.receiveSecond(left))
        assertEquals(90, left.bufferAt(0).bytes.byteAt(0))
        left.release()
        assertEquals(0, old.closes, "the left link was closed before the move said the server had switched")
        // Only the move's own event closes it.
        moved.closeSecond()
        assertEquals(1, old.closes)
        assertEquals(0, new.closes)
        assertIs<ReceiveBatchResult.Nothing>(moved.receiveSecond(batch()))
    }

    /** A second socket that says it is closed is told once it is read empty, so its slot is free for the next one. */
    @Test
    fun aSecondSocketThatEndedIsReadEmptyAndThenToldAsClosed() {
        val capability = LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS))
        val new = ScriptedLink(capability)
        var probe = SocketProbe.Open
        val local = PeerKey.v4(50000, 0x7F000001L)
        val moving =
            LinkBatchIo(
                Opened.Link(ScriptedLink(capability), NoPaths, LinkGroups.None, local, GrantedSocketBuffers.NotReported),
                {
                    _,
                    _,
                    _,
                    ->
                    BesideLink.Made(Opened.Link(new, NoPaths, LinkGroups.None, local, GrantedSocketBuffers.NotReported), peerPath)
                },
                { link -> if (link === new) probe else SocketProbe.Open },
                slab,
                ledger = LinkLedger(),
            )
        moving.openBeside(peerPath, SocketTicket(1), SocketPin.Default)
        assertIs<ReceiveBatchResult.Nothing>(moving.receiveSecond(batch()))
        new.reads += Read(lengths = intArrayOf(7), firstByte = 70)
        probe = SocketProbe.Closed
        val last = batch()
        assertIs<ReceiveBatchResult.GotLast>(moving.receiveSecond(last))
        last.release()
        assertSame(UdpError.SocketClosed, assertIs<ReceiveBatchResult.Failed>(moving.receiveSecond(batch())).error)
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
        assertIs<BatchCapability.Segmented>(io.capability)
        // [1200 1200 700] a shorter one ends its group; [900 900] and a longer one starts the next; [1000 1000 400].
        assertIs<SendBatchResult.AllTaken>(io.send(sendBatch(1200, 1200, 700, 900, 900, 1000, 1000, 400)))
        assertEquals(listOf(1200, 1200, 700, 900, 900, 1000, 1000, 400), link.sends.single().map { it.length })
        assertEquals(listOf(1200, 1200, 1200, 900, 900, 1000, 1000, 1000), link.sends.single().map { it.segmentSize })
    }

    @Test
    fun aGroupHoldsNoMoreDatagramsThanTheKernelCutsInOneMessage() {
        val link = ScriptedLink(LinkCapability(SendBatching.Segmented(SLOTS, 2), ReceiveBatching.OneByOne))
        val io = io(link)
        // Two to a group: [1200 1000] ends at the shorter; [1000 1000] is full; the 900 starts [900 800].
        assertIs<SendBatchResult.AllTaken>(io.send(sendBatch(1200, 1000, 1000, 1000, 900, 800)))
        assertEquals(listOf(1200, 1200, 1000, 1000, 900, 900), link.sends.single().map { it.segmentSize })
    }

    @Test
    fun aLinkWithNoSegmentsIsToldEachDatagramsOwnSize() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.OneByOne))
        val io = io(link)
        assertIs<BatchCapability.Multi>(io.capability)
        assertIs<SendBatchResult.AllTaken>(io.send(sendBatch(1200, 1200, 700)))
        assertEquals(listOf(1200, 1200, 700), link.sends.single().map { it.segmentSize })
    }

    @Test
    fun aGroupEndsAtTheKernelsByteLimit() {
        val link = ScriptedLink(LinkCapability(SendBatching.Segmented(SLOTS, 64), ReceiveBatching.OneByOne))
        val io = io(link)
        // Seven of 9000 are 63000 bytes, within the 65000 a message carries; an eighth, though shorter, would make 72000 and starts a group.
        assertIs<SendBatchResult.AllTaken>(io.send(sendBatch(9000, 9000, 9000, 9000, 9000, 9000, 9000, 8000, datagram = 9000)))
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
        assertIs<SendBatchResult.AllTaken>(io(multi).send(sendBatch(*IntArray(burst) { 1200 })))
        assertCallsWithin(multi.sendCalls, burst, SLOTS, "send")
        val segmented = ScriptedLink(LinkCapability(SendBatching.Segmented(SLOTS, 16), ReceiveBatching.OneByOne))
        assertIs<SendBatchResult.AllTaken>(io(segmented).send(sendBatch(*IntArray(SLOTS) { 1200 })))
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
            val result = io.receive(batch)
            delivered += batch.count
            batch.release()
            if (result is ReceiveBatchResult.GotLast || result is ReceiveBatchResult.Nothing) return delivered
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
                io.receive(batch)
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

    private fun batchPool(batch: ReceiveBatch): FixedPool<ReceiveBuffer> = poolOf(batch)

    private fun drained(pool: FixedPool<ReceiveBuffer>): Int {
        var n = 0
        while (pool.tryTake() is ReceiveBuffer) n++
        return n
    }

    private fun poolOf(batch: ReceiveBatch): FixedPool<ReceiveBuffer> {
        val field = ReceiveBatch::class.java.getDeclaredField("pool")
        field.isAccessible = true

        @Suppress("UNCHECKED_CAST")
        return field.get(batch) as FixedPool<ReceiveBuffer>
    }

    @Test
    fun aReadIntoABatchStillHoldingTheLastReadsDatagramsBreachesWithTheCountItHeld() {
        val link = ScriptedLink(LinkCapability(SendBatching.Multi(SLOTS), ReceiveBatching.Multi(SLOTS)))
        link.reads += Read(lengths = intArrayOf(100, 200), firstByte = 1)
        val batch = batch()
        val io = io(link)
        io.receive(batch)
        val breach = assertFailsWith<BatchNotEmpty> { io.receive(batch) }
        assertEquals(2, breach.held)
    }

    @Test
    fun aSlabThatDoesNotFitItsMemoryBreachesWithTheSizesThatBrokeIt() {
        val tooMany = assertFailsWith<SlabDoesNotFit> { ReceiveSlab(nativeBytes(2 * DATAGRAM), 3, DATAGRAM) }
        assertEquals(Triple(3, DATAGRAM, 2 * DATAGRAM), Triple(tooMany.slots, tooMany.slotBytes, tooMany.capacity))
        val noSlot = assertFailsWith<SlabDoesNotFit> { ReceiveSlab(nativeBytes(DATAGRAM), 0, DATAGRAM) }
        assertEquals(0, noSlot.slots)
    }

    /** A datagram that was refused is that datagram's, and by QUIC's own name: only a socket that is gone ends the socket. */
    @Test
    fun aRefusalIsNamedByItsParentAndNoRouteToTheHostKeepsItsName() {
        val names =
            mapOf(
                DatagramRefusal.PeerRefusal.Unreachable.Port to UdpError.PortUnreachable,
                DatagramRefusal.PeerRefusal.Unreachable.Protocol to UdpError.HostUnreachable,
                DatagramRefusal.PeerRefusal.Unreachable.HeaderRefused to UdpError.HostUnreachable,
                DatagramRefusal.PeerRefusal.Unreachable.Host to UdpError.HostUnreachable,
                DatagramRefusal.PeerRefusal.Unreachable.Network to UdpError.NetworkUnreachable,
                DatagramRefusal.PeerRefusal.Unreachable.Interface to UdpError.NetworkUnreachable,
                DatagramRefusal.LinkRefusal.NetworkGone to UdpError.NetworkUnreachable,
                DatagramRefusal.NotNow.NoBuffers to UdpError.NoBufferSpace,
                DatagramRefusal.NotNow.WouldBlock to UdpError.WouldBlock,
                DatagramRefusal.LinkRefusal.Closed to UdpError.SocketClosed,
            )
        for ((refusal, name) in names) assertSame(name, udpErrorOf(refusal), "$refusal")
        assertIs<UdpError.Unnamed>(udpErrorOf(DatagramRefusal.PeerRefusal.SendFailed(DatagramRefusal.LinkRefusal.Broken.Io)))
    }

    @Test
    fun aRefusalWithNoNamedErrorCarriesTheRefusalItself() {
        val named = assertIs<UdpError.Unnamed>(udpErrorOf(DatagramRefusal.LinkRefusal.Broken.Invalid))
        val breach = assertIs<LinkRefused>(named.thrown.throwable)
        assertEquals(DatagramRefusal.LinkRefusal.Broken.Invalid, breach.refusal)
        assertEquals("Invalid", breach.message?.substringAfterLast('.'), "a log of the end names the refusal")
    }

    @Test
    fun aSocketTheSystemTookBackIsTheSocketsEndAsAClosedOneIs() {
        assertEquals(UdpError.SocketClosed, udpErrorOf(DatagramRefusal.LinkRefusal.Broken.Aborted))
        assertEquals(udpErrorOf(DatagramRefusal.LinkRefusal.Closed), udpErrorOf(DatagramRefusal.LinkRefusal.Broken.Aborted))
    }

    @Test
    fun aFreedSlabSourceFailsItsNextAskWithTheTypedStop() {
        val source = SlabSource(BatchLimits(SLOTS, DATAGRAM), BufferFactory.Default)
        source.free()
        val failed = assertIs<SlabMade.Failed>(source.slab())
        assertIs<SlabSourceStopped>(failed.failure)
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
        for (i in 0 until records.count) records.settle(i, RecordOutcome.Sent)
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

@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
private object NoPaths : LinkPaths {
    override fun openBeside(
        local: PeerKey,
        binding: com.ditchoom.transport.NetworkBinding,
    ): Beside = Beside.Unsupported

    override fun settleBeside(): Beside = Beside.Unsupported

    override fun promote() = Unit

    override fun reopen(): Reopened = Reopened.SameEndpoint

    override fun closeSecond() = Unit
}
