@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

private class Sends(
    override val count: Int,
) : SendRecords {
    override val memory: PlatformBuffer = BufferFactory.Default.allocate(64.bytes)
    val settled = arrayOfNulls<RecordOutcome>(count)

    override fun offset(index: Int) = index * 2

    override fun length(index: Int) = 2

    override fun segmentSize(index: Int) = 2

    override fun target(index: Int) = PeerKey.Unknown

    override fun source(index: Int) = PeerKey.Unknown

    override fun settle(
        index: Int,
        outcome: RecordOutcome,
    ) {
        settled[index] = outcome
    }
}

private class Slots(
    override val capacity: Int,
    override val slotBytes: Int,
) : ReceiveRecords {
    override val memory: PlatformBuffer = BufferFactory.Default.allocate((capacity * slotBytes).bytes)
    val filled = mutableListOf<Triple<Int, Int, Int>>()
    val cut = mutableListOf<Int>()

    override fun truncated(
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ) {
        cut += port
    }

    override fun fill(
        index: Int,
        offset: Int,
        length: Int,
    ) {
        filled += Triple(index, offset, length)
    }

    override fun from(
        index: Int,
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ) {}
}

class DatagramLinkEachTests {
    @Test
    fun defaultsAreTrue() {
        val link =
            object : DatagramLink {
                override val waits: LinkWaits = LinkWaits.Completions

                override fun maxPayload(peer: PeerKey) = PayloadLimit.of(1200)

                override fun send(records: SendRecords) = records.sendEach { _, _, _, _ -> RecordOutcome.Sent }

                override fun receive(into: ReceiveRecords) = ReceiveResult.Empty

                override fun close() = LinkClosed.Closed
            }
        assertSame(LinkInfo.Nothing, link.info)
        assertSame(SendBatching.OneByOne, link.capability.send)
        assertSame(ReceiveBatching.OneByOne, link.capability.receive)
        link.forget(PeerKey.Unknown)
    }

    @Test
    fun sendEachStopsAtTheFirstNoRoomAndLeavesTheRest() {
        val records = Sends(5)
        var asked = 0
        val result =
            records.sendEach { _, _, _, _ ->
                when (asked++) {
                    0 -> RecordOutcome.Sent
                    1 -> RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Host)
                    else -> RecordOutcome.WouldBlock
                }
            }
        assertEquals(3, asked)
        assertEquals(2, (result as SendResult.Took).count)
        assertSame(RecordOutcome.WouldBlock, records.settled[2])
        assertEquals(null, records.settled[3])
    }

    @Test
    fun sendEachGivesEachRecordsPlace() {
        val records = Sends(3)
        val seen = mutableListOf<Pair<Int, Int>>()
        val result =
            records.sendEach { memory, offset, length, _ ->
                assertSame(records.memory, memory)
                seen += offset to length
                RecordOutcome.Sent
            }
        assertEquals(listOf(0 to 2, 2 to 2, 4 to 2), seen)
        assertEquals(3, (result as SendResult.Took).count)
    }

    @Test
    fun receiveEachAnswersEmptyGotBacklogAndCountsTheTooLarge() {
        assertSame(ReceiveResult.Empty, Slots(4, 8).receiveEach { _, _, _, _ -> Arrival.Nothing })

        val some = Slots(4, 8)
        var n = 0
        val got =
            some.receiveEach { index, _, offset, room ->
                assertEquals(8, room)
                if (n++ < 2) some.got(index, offset, 3, PeerKey.Unknown) else Arrival.Nothing
            }
        assertTrue(got is ReceiveResult.Got && got.count == 2)
        assertEquals(listOf(Triple(0, 0, 3), Triple(1, 8, 3)), some.filled)

        val full = Slots(3, 8)
        var m = 0
        val backlog =
            full.receiveEach { index, _, offset, _ ->
                if (m++ == 1) full.tooLarge(PeerKey.Unknown) else full.got(index, offset, 1, PeerKey.Unknown)
            }
        assertTrue(backlog is ReceiveResult.Backlog && backlog.count == 2)
        assertEquals(1, full.cut.size)
    }
}
