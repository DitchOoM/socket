package com.ditchoom.socket.quic.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.managed
import com.ditchoom.socket.quic.QuicheConn
import com.ditchoom.socket.quic.StubQuicheApi
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.life.QuicheConnRef
import com.ditchoom.socket.quic.core.observe.ConnCounts
import com.ditchoom.socket.quic.core.testing.nativeBytes
import com.ditchoom.socket.quic.core.testing.testLoopMemory
import com.ditchoom.socket.quic.core.time.Nanos
import com.ditchoom.socket.quic.core.udp.MadeMemory
import com.ditchoom.socket.quic.core.udp.MemoryNotAddressable
import com.ditchoom.socket.quic.core.udp.SocketTicket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A datagram that reaches the loop while a caller is inside is copied into a slot made once and reused, never dropped while memory can be had. */
class IngressTests {
    private val q = QuicheConnRef(StubQuicheApi(), QuicheConn(1L))
    private val counts = ConnCounts()
    private val datagram = nativeBytes(16).also { for (i in 0 until 16) it.owner.set(i, i.toByte()) }

    @Test
    fun aCopyTakesTheLoopsSlotThenOneMadeOnUseThatIsTakenAgainOnceGivenBack() {
        val shared = testLoopMemory(copies = 1)
        val ingress = Ingress(q, shared, BufferFactory.Default, counts, { Nanos(0) })

        val first = assertIs<SlotRecv>(ingress.copy(datagram, 16, FROM, SocketTicket.FIRST))
        val loops = assertIs<CopySlot>(shared.slots[LoopMemory.COPY_CAP - 1])
        assertEquals(16, loops.fill.length)
        assertEquals(15, loops.bytes.byteAt(15))
        assertEquals(0, shared.slots.madeOnUse(), "the loop's own slot is taken first")
        val second = assertIs<SlotRecv>(ingress.copy(datagram, 16, FROM, SocketTicket.FIRST))
        assertEquals(1, shared.slots.madeOnUse(), "with the loop's slot in use, one is made")
        assertEquals(2L, counts.datagramsCopied)

        second.gone(ConnEnd.Released)
        assertIs<SlotRecv>(ingress.copy(datagram, 16, FROM, SocketTicket.FIRST))
        assertEquals(1, shared.slots.madeOnUse(), "a slot given back is taken again, none made")
        first.gone(ConnEnd.Released)
        assertEquals(LoopMemory.COPY_CAP - 1, shared.slots.available(), "a copy answered as gone gives its slot back")
    }

    @Test
    fun connectionsOnOneLoopShareItsCopySlots() {
        val shared = testLoopMemory(copies = 1)
        val one = Ingress(q, shared, BufferFactory.Default, counts, { Nanos(0) })
        val other = Ingress(QuicheConnRef(StubQuicheApi(), QuicheConn(2L)), shared, BufferFactory.Default, ConnCounts(), { Nanos(0) })

        val held = assertIs<CopiedWork>(one.copy(datagram, 16, FROM, SocketTicket.FIRST))
        assertEquals(LoopMemory.COPY_CAP - 1, shared.slots.available(), "one connection's copy holds one of the loop's slots")
        assertIs<CopiedWork>(other.copy(datagram, 16, FROM, SocketTicket.FIRST))
        assertEquals(LoopMemory.COPY_CAP - 2, shared.slots.available(), "the other connection's copy took the next")
        held.gone(ConnEnd.Released)
        assertEquals(LoopMemory.COPY_CAP - 1, shared.slots.available())
    }

    @Test
    fun pastTheCapACopyTakesMemoryOfItsOwn() {
        val shared = testLoopMemory(copies = 0)
        val ingress = Ingress(q, shared, BufferFactory.Default, counts, { Nanos(0) })
        val held = List(LoopMemory.COPY_CAP) { assertIs<SlotRecv>(ingress.copy(datagram, 16, FROM, SocketTicket.FIRST)) }
        assertEquals(LoopMemory.COPY_CAP, shared.slots.madeOnUse())

        val past = assertIs<CopiedWork>(ingress.copy(datagram, 16, FROM, SocketTicket.FIRST))
        assertTrue(past !is SlotRecv, "past the cap the copy is memory of its own")
        assertEquals(LoopMemory.COPY_CAP + 1L, counts.datagramsCopied)
        past.gone(ConnEnd.Released)
        held.forEach { it.gone(ConnEnd.Released) }
        shared.close()
        assertEquals(0, shared.slots.madeOnUse(), "the close freed every slot made on use")
    }

    @Test
    fun aSlotWhoseMemoryCannotBeMadeGoesBackAndTheCopyTakesMemoryOfItsOwn() {
        val shared = testLoopMemory(copies = 0, more = { MadeMemory.Failed(MemoryNotAddressable()) })
        val ingress = Ingress(q, shared, BufferFactory.Default, counts, { Nanos(0) })
        val copy = assertIs<CopiedWork>(ingress.copy(datagram, 16, FROM, SocketTicket.FIRST))
        assertTrue(copy !is SlotRecv)
        assertEquals(LoopMemory.COPY_CAP, shared.slots.available(), "the slot went back")
        copy.gone(ConnEnd.Released)
    }

    @Test
    fun aFactoryWithoutNativeMemoryDropsTheDatagramAndCountsIt() {
        val shared = testLoopMemory(copies = 0, more = { MadeMemory.Failed(MemoryNotAddressable()) })
        val ingress = Ingress(q, shared, BufferFactory.managed(), counts, { Nanos(0) })
        assertSame(Copy.Dropped, ingress.copy(datagram, 16, FROM, SocketTicket.FIRST))
        assertEquals(1L, counts.datagramsDropped)
    }
}

private val FROM =
    com.ditchoom.socket.quic
        .PathKey(4, 443, 0L, 0x7F000001L)
