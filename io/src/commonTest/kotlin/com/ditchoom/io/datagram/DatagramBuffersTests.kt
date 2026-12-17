@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class DatagramBuffersTests {
    private val a = PeerKey.v4(1, 0x0A000001u)
    private val b = PeerKey.v4(2, 0x0A000002u)
    private val net = VirtualDatagramNet(BufferFactory.Default)
    private val link = net.link(a)

    @Test
    fun theOutboxIsARingKeepingOrderAcrossWrapAround() {
        val out = DatagramOutbox(link, BufferFactory.Default, 3, 16)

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
        val out = DatagramOutbox(link, BufferFactory.Default, 1, 16)
        out.buffer(a).writeLong(1)
        assertEquals(Put.Taken, out.cut(b))
        assertEquals(0, out.buffer(a).remaining())
        assertEquals(Put.Full, out.cut(b))
        assertEquals(1, out.count)
        val payload = BufferFactory.Default.allocate(4.bytes)
        payload.writeInt(9)
        payload.resetForRead()
        assertEquals(Put.Full, out.put(b, a, payload))
        assertEquals(4, payload.remaining(), "a refused payload is left unread")
    }

    @Test
    fun aCutWithNothingWrittenOrNoBufferIsRefusedAndAPayloadOverTheSlotCannotBeSent() {
        val out = DatagramOutbox(link, BufferFactory.Default, 2, 4)
        assertEquals(Put.Full, out.cut(b))
        out.buffer(a)
        assertEquals(Put.Full, out.cut(b))
        val big = BufferFactory.Default.allocate(8.bytes)
        big.writeLong(1)
        big.resetForRead()
        assertEquals(Put.Full, out.put(b, a, big))
        assertEquals(0, out.count)
        assertEquals(4, out.buffer(a).remaining(), "the window is one slot")
    }

    @Test
    fun putCopiesTheReadBytesOnceAndAnUnsettledRecordReadsAsWouldBlock() {
        val out = DatagramOutbox(link, BufferFactory.Default, 2, 16)
        val payload = BufferFactory.Default.allocate(8.bytes)
        payload.writeLong(0x0102030405060708L)
        payload.resetForRead()
        assertEquals(Put.Taken, out.put(b, a, payload, EcnMark.Ect0))
        assertEquals(0, payload.remaining())
        assertEquals(0x0102030405060708L, out.memory.getLong(out.offset(0)))
        assertEquals(EcnMark.Ect0, out.mark(0))
        assertSame(RecordOutcome.WouldBlock, out.outcome(0))
        assertFailsWith<IllegalArgumentException> { out.consume(2) }
    }

    @Test
    fun theInboxKeepsSlotsAndAViewWindowsOnlyTheDatagram() {
        val inbox = DatagramInbox(BufferFactory.Default, 4, 32)
        assertEquals(32, inbox.slotBytes)
        inbox.memory.setLimit(inbox.memory.capacity)
        inbox.memory.position(32)
        inbox.memory.writeLong(0x1122334455667788L)
        inbox.memory.position(0)
        inbox.fill(1, 32, 8, b, a, EcnMark.CongestionExperienced, KernelArrival.of(5L), ArrivedHopLimit.of(64))
        val view = inbox.view(1)
        assertEquals(8, view.remaining())
        assertEquals(0x1122334455667788L, view.readLong())
        assertEquals(b, inbox.peer(1))
        assertEquals(a, inbox.arrivedOn(1))
        assertEquals(EcnMark.CongestionExperienced, inbox.mark(1))
        assertEquals(64, inbox.hopLimit(1).value)
        inbox.release()
        assertEquals(0, inbox.memory.position())
        assertEquals(inbox.memory.capacity, inbox.memory.limit())
    }

    @Test
    fun theInboxRefusesAFillThatIsNotASlotOfIt() {
        val inbox = DatagramInbox(BufferFactory.Default, 2, 16)
        assertFailsWith<IllegalStateException> { inbox.fill(0, 0, 17, a, a, EcnMark.NotEct, KernelArrival.Absent, ArrivedHopLimit.Absent) }
        assertFailsWith<IllegalStateException> { inbox.fill(2, 0, 1, a, a, EcnMark.NotEct, KernelArrival.Absent, ArrivedHopLimit.Absent) }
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
