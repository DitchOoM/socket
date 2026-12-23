@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A caller's records: fixed storage, reused by every pass. */
private class Records(
    val targets: Array<PeerKey>,
) : SendRecords {
    override val count: Int = targets.size
    override val memory: PlatformBuffer = BufferFactory.Default.allocate(64.bytes)
    val outcomes = arrayOfNulls<RecordOutcome>(targets.size)

    override fun offset(index: Int) = index

    override fun length(index: Int) = 1

    override fun segmentSize(index: Int) = 1

    override fun target(index: Int) = targets[index]

    override fun source(index: Int) = PeerKey.Unknown

    override fun settle(
        index: Int,
        outcome: RecordOutcome,
    ) {
        outcomes[index] = outcome
    }
}

/** A link on an unconnected socket whose [dead] peers refuse and whose [full] flag blocks the socket. */
private class UnconnectedLink(
    val dead: Set<PeerKey>,
    var full: Boolean = false,
) : DatagramLink {
    val sentTo = ArrayList<PeerKey>()
    val forgotten = ArrayList<PeerKey>()
    var pathLimits = mapOf<PeerKey, PayloadLimit>()
    override val info = LinkInfo.Nothing
    override val capability = LinkCapability(SendBatching.OneByOne, ReceiveBatching.OneByOne)
    override val waits: LinkWaits = LinkWaits.Callbacks(LoopWake())

    override fun maxPayload(peer: PeerKey): PayloadLimit = pathLimits[peer] ?: PayloadLimit.of(1200)

    override fun send(records: SendRecords): SendResult {
        for (i in 0 until records.count) {
            val peer = records.target(i)
            when {
                peer in dead -> records.settle(i, RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Port))
                full -> {
                    records.settle(i, RecordOutcome.WouldBlock)
                    return if (i == 0) SendResult.Refused(DatagramRefusal.NotNow.WouldBlock) else SendResult.Took(i)
                }
                else -> {
                    sentTo += peer
                    records.settle(i, RecordOutcome.Sent)
                }
            }
        }
        return SendResult.Took(records.count)
    }

    override fun receive(into: ReceiveRecords): ReceiveResult = ReceiveResult.Empty

    override fun forget(peer: PeerKey) {
        forgotten += peer
    }

    override fun close(): LinkClosed = LinkClosed.Closed
}

class DatagramLinkGapTests {
    private val a = PeerKey.v4(9, 0x0A000001L)
    private val b = PeerKey.v4(9, 0x0A000002L)

    @Test
    fun aRefusedRecordForPeerADoesNotBlockALaterRecordForPeerB() {
        val link = UnconnectedLink(dead = setOf(a))
        val records = Records(arrayOf(a, b, a, b))
        val result = link.send(records)
        assertEquals(4, (result as SendResult.Took).count)
        assertEquals(listOf(b, b), link.sentTo)
        val first = records.outcomes[0] as RecordOutcome.Refused
        assertSame(DatagramRefusal.PeerRefusal.Unreachable.Port, first.reason)
        assertSame(RecordOutcome.Sent, records.outcomes[1])
        assertTrue(records.outcomes[2] is RecordOutcome.Refused)
        assertSame(RecordOutcome.Sent, records.outcomes[3])
    }

    @Test
    fun aFullSocketSettlesWouldBlockAndKeepsTheRestForTheNextPass() {
        val link = UnconnectedLink(dead = setOf(a))
        link.full = true
        val records = Records(arrayOf(a, b, b))
        val result = link.send(records)
        assertEquals(1, (result as SendResult.Took).count)
        assertTrue(records.outcomes[0] is RecordOutcome.Refused)
        assertSame(RecordOutcome.WouldBlock, records.outcomes[1])
        assertEquals(emptyList(), link.sentTo)
    }

    @Test
    fun settledOutcomesReuseTheSameObjectsPassAfterPass() {
        val link = UnconnectedLink(dead = emptySet())
        val records = Records(arrayOf(b))
        link.send(records)
        val first = records.outcomes[0]
        link.send(records)
        assertSame(first, records.outcomes[0])
    }

    @Test
    fun maxPayloadIsPerPeerWhereThePathIsKnownElseTheLinkValue() {
        val link = UnconnectedLink(dead = emptySet())
        link.pathLimits = mapOf(a to PayloadLimit.of(1000))
        assertEquals(PayloadLimit.of(1000), link.maxPayload(a))
        assertEquals(PayloadLimit.of(1200), link.maxPayload(b))
        assertEquals(PayloadLimit.of(1200), link.maxPayload(PeerKey.Unknown))
    }

    @Test
    fun anUnknownPayloadLimitFoldsToUnknown() {
        assertEquals("unknown", PayloadLimit.Unknown.fold(known = { "known" }, unknown = { "unknown" }))
        assertEquals("known", PayloadLimit.of(1).fold(known = { "known" }, unknown = { "unknown" }))
        assertFailsWith<IllegalArgumentException> { PayloadLimit.of(0) }
    }

    @Test
    fun ecnUnknownIsNotNotEct() {
        assertNotEquals(Ecn.NotEct, Ecn.Unknown)
        assertEquals(5, Ecn.entries.size)
        val inbox = DatagramInbox(BufferFactory.Default, capacity = 1, slotBytes = 8)
        try {
            inbox.fill(0, 0, 1)
            assertEquals(Ecn.Unknown, inbox.mark(0))
            inbox.mark(0, Ecn.NotEct)
            assertEquals(Ecn.NotEct, inbox.mark(0))
        } finally {
            inbox.free()
        }
    }

    @Test
    fun aSlotCarriesTheFactsASetterToldAndFillResetsThemToUnknown() {
        val inbox = DatagramInbox(BufferFactory.Default, capacity = 1, slotBytes = 8)
        try {
            inbox.fill(0, 0, 1)
            inbox.from(0, a)
            inbox.arrivedOn(0, b)
            inbox.group(0, b)
            inbox.mark(0, Ecn.Ect0)
            inbox.hopLimit(0, HopLimit.of(255))
            inbox.via(0, Via.of(InterfaceIndex(7)))
            assertEquals(a, inbox.peer(0))
            assertEquals(b, inbox.arrivedOn(0))
            assertEquals(b, inbox.group(0))
            assertEquals(255, inbox.hopLimit(0).fold(known = { it }, unknown = { -1 }))
            assertEquals(7L, inbox.via(0).fold(known = { it.value }, unknown = { -1L }))
            inbox.fill(0, 0, 1)
            assertEquals(PeerKey.Unknown, inbox.peer(0))
            assertEquals(PeerKey.Unknown, inbox.arrivedOn(0))
            assertEquals(PeerKey.Unknown, inbox.group(0))
            assertEquals(Ecn.Unknown, inbox.mark(0))
            assertEquals(-1, inbox.hopLimit(0).fold(known = { it }, unknown = { -1 }))
            assertEquals(-1L, inbox.via(0).fold(known = { it.value }, unknown = { -1L }))
            assertFailsWith<IllegalArgumentException> { HopLimit.of(256) }
            assertEquals(0, HopLimit.of(0).fold(known = { it }, unknown = { -1 }))
        } finally {
            inbox.free()
        }
    }

    @Test
    fun theSameBitsAreTheSameKeyOnEveryDatagramAndAnIpv4RecordWithJunkInItsHighWordIsStillV4() {
        val inbox = DatagramInbox(BufferFactory.Default, capacity = 2, slotBytes = 8)
        try {
            inbox.fill(0, 0, 1)
            inbox.from(0, PeerFamily.V4, a.port, 0L, a.lo, 0)
            inbox.fill(1, 1, 1)
            inbox.from(1, PeerFamily.V4, a.port, 0x1234L, a.lo, 9)
            assertSame(inbox.peer(0), inbox.peer(1))
            assertEquals(a, inbox.peer(0))
            assertEquals(a.port, inbox.fromPort(0))
            assertEquals(a.lo, inbox.fromLo(1))
        } finally {
            inbox.free()
        }
    }
}
