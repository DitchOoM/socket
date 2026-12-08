package com.ditchoom.socket.quic.core.udp

import com.ditchoom.socket.quic.PathKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

/** [SocketTable] and its [SocketSlots]: a ticket finds its own socket or nothing, never a later one in its slot. */
class SocketTableTests {
    private val closed = ArrayList<Int>()
    private val listener = SocketSlot.Held(SocketTicket.FIRST, DescriptorCell(3), SocketScope.Wildcard, 6)
    private val slots = SocketSlots(SocketTable(listener, capacity = 3)) { closed.add(it) }
    private val tuple = SocketScope.Tuple(PathKey(6, 443, 0L, 1L), PathKey(6, 50_000, 0L, 9L))

    @Test
    fun theListenerHoldsTheFirstTicketAndIsNeverRetiredHere() {
        assertSame(listener, slots.table.at(SocketTicket.FIRST))
        assertIs<SocketSlot.Empty>(slots.retire(SocketTicket.FIRST))
        assertSame(listener, slots.table.at(SocketTicket.FIRST))
    }

    @Test
    fun aPublishedSocketIsFoundByItsTicketUntilItIsRetired() {
        val held = assertIs<Publish.Placed>(slots.publish(11, tuple, 6)).held
        assertNotEquals(SocketTicket.FIRST, held.ticket)
        assertSame(held, slots.table.at(held.ticket))
        assertSame(held, slots.retire(held.ticket))
        assertIs<SocketSlot.Empty>(slots.table.at(held.ticket))
        assertEquals(listOf(11), closed, "no sender was inside: closed at once")
    }

    @Test
    fun aRetiredTicketNeverFindsTheSocketPublishedInItsSlotSince() {
        val first = assertIs<Publish.Placed>(slots.publish(11, tuple, 6)).held
        slots.retire(first.ticket)
        val second = assertIs<Publish.Placed>(slots.publish(12, tuple, 6)).held
        assertEquals(first.ticket.index, second.ticket.index, "the freed slot is reused")
        assertEquals(first.ticket.generation + 1, second.ticket.generation)
        assertIs<SocketSlot.Empty>(slots.table.at(first.ticket))
        assertSame(second, slots.table.at(second.ticket))
    }

    @Test
    fun aFullTableRefusesAndARetiredTicketRetiresNothingTwice() {
        val a = assertIs<Publish.Placed>(slots.publish(11, tuple, 6)).held
        assertIs<Publish.Placed>(slots.publish(12, tuple, 6))
        assertIs<Publish.Full>(slots.publish(13, tuple, 6))
        slots.retire(a.ticket)
        assertIs<SocketSlot.Empty>(slots.retire(a.ticket))
        assertEquals(listOf(11), closed)
    }

    @Test
    fun aTicketPastTheTableFindsNothing() {
        assertIs<SocketSlot.Empty>(slots.table.at(SocketTicket.of(SocketTicket.MAX_INDEX - 1, 0)))
    }
}
