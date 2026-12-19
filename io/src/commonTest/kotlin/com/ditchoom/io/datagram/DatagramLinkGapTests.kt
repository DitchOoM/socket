@file:OptIn(InternalIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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

    override fun mark(index: Int) = EcnMark.NotEct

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
    override val capability = LinkCapability(SendBatching.OneByOne, ReceiveBatching.OneByOne)
    override val waits: LinkWaits = LinkWaits.Callbacks(LoopWake())

    override fun maxPayload(peer: PeerKey): PayloadLimit = pathLimits[peer] ?: PayloadLimit.of(1200)

    override fun send(records: SendRecords): SendResult {
        for (i in 0 until records.count) {
            val peer = records.target(i)
            when {
                peer in dead -> records.settle(i, RecordOutcome.Refused(DatagramRefusal.PortUnreachable))
                full -> {
                    records.settle(i, RecordOutcome.WouldBlock)
                    return if (i == 0) SendResult.Refused(DatagramRefusal.WouldBlock) else SendResult.Took(i)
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

private class Slots : ReceiveRecords {
    override val capacity = 1
    override val slotBytes = 8
    override val memory: PlatformBuffer = BufferFactory.Default.allocate(8.bytes)
    var mark: EcnMark? = null
    var arrival: KernelArrival? = null
    var hop: ArrivedHopLimit? = null
    var cut = 0

    override fun truncated() {
        cut++
    }

    override fun fill(
        index: Int,
        offset: Int,
        length: Int,
        peer: PeerKey,
        arrivedOn: PeerKey,
        mark: EcnMark,
        arrival: KernelArrival,
        hopLimit: ArrivedHopLimit,
    ) {
        this.mark = mark
        this.arrival = arrival
        hop = hopLimit
    }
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
        assertSame(DatagramRefusal.PortUnreachable, first.reason)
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
        assertEquals(1000.bytes, link.maxPayload(a).bytes)
        assertEquals(1200.bytes, link.maxPayload(b).bytes)
        assertEquals(1200.bytes, link.maxPayload(PeerKey.Unknown).bytes)
    }

    @Test
    fun anUnknownPayloadLimitSaysSoAndRefusesToBeRead() {
        assertFalse(PayloadLimit.Unknown.isKnown)
        assertFailsWith<IllegalStateException> { PayloadLimit.Unknown.bytes }
        assertTrue(PayloadLimit.of(1).isKnown)
        assertFailsWith<IllegalArgumentException> { PayloadLimit.of(0) }
    }

    @Test
    fun ecnUnknownIsNotNotEct() {
        assertNotEquals(EcnMark.NotEct, EcnMark.Unknown)
        assertEquals(5, EcnMark.entries.size)
        val slots = Slots()
        slots.fill(0, 0, 1, a, PeerKey.Unknown, EcnMark.Unknown, KernelArrival.Absent, ArrivedHopLimit.Absent)
        assertEquals(EcnMark.Unknown, slots.mark)
    }

    @Test
    fun aSlotCarriesTheKernelArrivalAndHopLimitOrTheirAbsence() {
        val slots = Slots()
        slots.fill(0, 0, 1, a, PeerKey.Unknown, EcnMark.Ect0, KernelArrival.of(42L), ArrivedHopLimit.of(255))
        assertEquals(42L, slots.arrival!!.nanos)
        assertEquals(255, slots.hop!!.value)
        slots.fill(0, 0, 1, a, PeerKey.Unknown, EcnMark.Ect0, KernelArrival.Absent, ArrivedHopLimit.Absent)
        assertFalse(slots.arrival!!.isStamped)
        assertFalse(slots.hop!!.isReported)
        assertFailsWith<IllegalStateException> { slots.arrival!!.nanos }
        assertFailsWith<IllegalStateException> { slots.hop!!.value }
        assertFailsWith<IllegalArgumentException> { ArrivedHopLimit.of(256) }
        assertFailsWith<IllegalArgumentException> { KernelArrival.of(-1L) }
        assertEquals(0, ArrivedHopLimit.of(0).value)
    }
}
