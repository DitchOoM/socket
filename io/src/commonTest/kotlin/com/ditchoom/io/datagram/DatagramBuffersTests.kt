@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Put
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class DatagramBuffersTests {
    private val memory = TestMemory()

    @AfterTest
    fun giveBack() = memory.releaseAll()

    private val a = PeerKey.v4(1, 0x0A000001u)
    private val b = PeerKey.v4(2, 0x0A000002u)
    private val net = VirtualDatagramNet(memory)
    private val link = net.link(a)

    @Test
    fun theOutboxIsARingKeepingOrderAcrossWrapAround() {
        val out = DatagramOutbox(link, memory, 3, 16)

        fun write(n: Long) {
            out.buffer(a).writeLong(n)
            assertEquals(Put.Taken, out.cut(b))
        }
        write(1)
        write(2)
        write(3)
        out.consume(2)
        write(4)
        write(5)
        assertEquals(3, out.count)
        assertEquals(listOf(3L, 4L, 5L), (0 until 3).map { out.memory.getLong(out.offset(it)) })
        assertEquals(listOf(8, 8, 8), (0 until 3).map { out.length(it) })
        assertEquals(listOf(b, b, b), (0 until 3).map { out.target(it) })
        assertEquals(listOf(a, a, a), (0 until 3).map { out.source(it) })
    }

    @Test
    fun aFullOutboxLendsNoRoomAndRefusesTheCutWithoutChangingAnything() {
        val out = DatagramOutbox(link, memory, 1, 16)
        out.buffer(a).writeLong(1)
        assertEquals(Put.Taken, out.cut(b))
        assertEquals(0, out.buffer(a).remaining())
        assertEquals(Put.Full, out.cut(b))
        assertEquals(1, out.count)
        val payload = memory.allocate(4.bytes)
        payload.writeInt(9)
        payload.resetForRead()
        assertEquals(Put.Full, out.put(b, a, payload))
        assertEquals(4, payload.remaining(), "a refused payload is left unread")
    }

    @Test
    fun aCutWithNothingWrittenOrNoBufferIsRefusedAndAPayloadOverTheSlotCannotBeSent() {
        val out = DatagramOutbox(link, memory, 2, 4)
        assertEquals(Put.Full, out.cut(b))
        out.buffer(a)
        assertEquals(Put.Full, out.cut(b))
        val big = memory.allocate(8.bytes)
        big.writeLong(1)
        big.resetForRead()
        assertEquals(Put.Full, out.put(b, a, big))
        assertEquals(0, out.count)
        assertEquals(4, out.buffer(a).remaining(), "the window is one slot")
    }

    @Test
    fun putCopiesTheReadBytesOnceAndAnUnsettledRecordReadsAsWouldBlock() {
        val out = DatagramOutbox(link, memory, 2, 16)
        val payload = memory.allocate(8.bytes)
        payload.writeLong(0x0102030405060708L)
        payload.resetForRead()
        assertEquals(Put.Taken, out.put(b, a, payload, SendOptions.Plain.mark(SendMark.Ect0)))
        assertEquals(8, payload.remaining(), "the payload is as it was")
        assertEquals(Put.Taken, out.put(a, b, payload))
        assertEquals(0x0102030405060708L, out.memory.getLong(out.offset(0)))
        assertEquals(0x0102030405060708L, out.memory.getLong(out.offset(1)))
        assertEquals(SendMark.Ect0, out.options(0).mark())
        assertSame(RecordOutcome.WouldBlock, out.outcome(0))
        assertFailsWith<IllegalArgumentException> { out.consume(3) }
    }

    /** The interface's own body, which an outlet that wraps another one gets. */
    @Test
    fun aPayloadPutThroughAWrappedOutletIsAsItWasToo() {
        val out = DatagramOutbox(link, memory, 2, 16)
        val wrapped =
            object : DatagramOutlet {
                override fun buffer(from: PeerKey) = out.buffer(from)

                override fun cut(
                    to: PeerKey,
                    with: SendOptions,
                ) = out.cut(to, with)

                override fun maxPayload(
                    to: PeerKey,
                    from: PeerKey,
                ) = out.maxPayload(to, from)

                override fun pathEpoch(from: PeerKey) = out.pathEpoch(from)
            }
        val payload = memory.allocate(8.bytes)
        payload.writeLong(7)
        payload.resetForRead()
        repeat(2) { assertEquals(Put.Taken, wrapped.put(b, a, payload)) }
        assertEquals(8, payload.remaining())
        assertEquals(listOf(7L, 7L), (0 until 2).map { out.memory.getLong(out.offset(it)) })
    }

    @Test
    fun theInboxKeepsSlotsAndAViewWindowsOnlyTheDatagram() {
        val inbox = DatagramInbox(memory, 4, 32)
        assertEquals(32, inbox.slotBytes)
        inbox.memory.setLimit(inbox.memory.capacity)
        inbox.memory.position(32)
        inbox.memory.writeLong(0x1122334455667788L)
        inbox.memory.position(0)
        inbox.fill(1, 32, 8)
        inbox.from(1, b)
        inbox.arrivedOn(1, a)
        inbox.mark(1, Ecn.Ce)
        inbox.hopLimit(1, HopLimit.of(64))
        val view = inbox.view(1)
        assertEquals(8, view.remaining())
        assertEquals(0x1122334455667788L, view.readLong())
        assertEquals(b, inbox.peer(1))
        assertEquals(a, inbox.arrivedOn(1))
        assertEquals(Ecn.Ce, inbox.mark(1))
        assertEquals(HopLimit.of(64), inbox.hopLimit(1))
        inbox.release()
        assertEquals(0, inbox.memory.position())
        assertEquals(inbox.memory.capacity, inbox.memory.limit())
    }

    @Test
    fun theInboxRefusesAFillThatIsNotASlotOfIt() {
        val inbox = DatagramInbox(memory, 2, 16)
        assertFailsWith<IllegalStateException> { inbox.fill(0, 0, 17) }
        assertFailsWith<IllegalStateException> { inbox.fill(2, 0, 1) }
    }

    @Test
    fun aDatagramMachineWaitsAreOnlyIdleOrATime() {
        val idle = DatagramWake.Idle
        val at = DatagramWake.at(com.ditchoom.sansio.Nanos(7))
        assertEquals("idle", idle.fold({ "idle" }, { "at" }))
        assertEquals(7L, at.fold({ -1L }, { it.raw }))
        assertEquals(at, at.earlier(idle))
        assertEquals(at, idle.earlier(at))
        assertEquals(DatagramWake.at(com.ditchoom.sansio.Nanos(3)), at.earlier(DatagramWake.at(com.ditchoom.sansio.Nanos(3))))
        assertEquals(DatagramWake.at(com.ditchoom.sansio.Nanos(0)), DatagramWake.at(com.ditchoom.sansio.Nanos(-5)))
    }
}
