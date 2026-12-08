@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.udp

import com.ditchoom.socket.quic.core.observe.LoopOnly
import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.isWildcard
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What a [SocketTable] slot holds: a socket, or nothing. */
internal sealed interface SocketSlot {
    data object Empty : SocketSlot

    /** The socket [ticket] names: its descriptor's [cell], its [scope], and its [family] (4 or 6). */
    class Held(
        val ticket: SocketTicket,
        val cell: DescriptorCell,
        val scope: SocketScope,
        val family: Int,
    ) : SocketSlot
}

/** What [SocketSlots.reserve] did. */
internal sealed interface Reserve {
    class Taken(
        val ticket: SocketTicket,
    ) : Reserve

    /** Every slot holds a socket. */
    data object Full : Reserve
}

/** What [SocketTable.publish] did. */
internal sealed interface Publish {
    class Placed(
        val held: SocketSlot.Held,
    ) : Publish

    /** Every slot holds a socket. */
    data object Full : Publish
}

/**
 * A server's sockets as its senders read them: slot 0 is the [listener] for the table's life, and each other slot holds
 * a socket the loop opened beside it, named by a ticket of the slot's index and generation. Only its [SocketSlots]
 * writes it, on the loop; a sender on any thread looks a ticket up with one array read, and a ticket whose socket was
 * retired finds [SocketSlot.Empty], never the socket published in its slot since: it sends through the listener instead.
 */
@Published
internal class SocketTable(
    val listener: SocketSlot.Held,
    /** Slots in all, the listener's included: 1 to [SocketTicket.MAX_INDEX]. */
    val capacity: Int,
) {
    private val slots = AtomicArray(Array<SocketSlot>(capacity) { if (it == 0) listener else SocketSlot.Empty })

    /** Any thread: the socket [ticket] names, or [SocketSlot.Empty] once it was retired. Allocates nothing. */
    fun at(ticket: SocketTicket): SocketSlot {
        val index = ticket.index
        if (index >= capacity) return SocketSlot.Empty
        val slot = slots.loadAt(index)
        return if (slot is SocketSlot.Held && slot.ticket == ticket) slot else SocketSlot.Empty
    }

    /** [SocketSlots]' alone: slot [index] holds [slot] from now on. */
    fun put(
        index: Int,
        slot: SocketSlot,
    ) = slots.storeAt(index, slot)
}

/**
 * The loop's side of a [table]: which slots are free and each slot's generation. It alone publishes and retires, each
 * descriptor in a cell that closes with [close] once its last sender leaves; the listener in slot 0 is never retired
 * here. Only the loop thread.
 */
@LoopOnly
internal class SocketSlots(
    val table: SocketTable,
    private val close: (fd: Int) -> Unit,
) {
    private val generations = IntArray(table.capacity)
    private val free = IntArray(table.capacity - 1) { table.capacity - 1 - it }
    private var freeCount = table.capacity - 1

    /** Once the socket [fd] is read dry: senders find it from now on by the ticket the answer names. */
    fun publish(
        fd: Int,
        scope: SocketScope,
        family: Int,
    ): Publish =
        when (val reserved = reserve()) {
            is Reserve.Full -> Publish.Full
            is Reserve.Taken -> Publish.Placed(place(SocketSlot.Held(reserved.ticket, cellOf(fd), scope, family)))
        }

    /** A slot for a socket not yet published: its ticket, which no sender finds until [place]. */
    fun reserve(): Reserve {
        if (freeCount == 0) return Reserve.Full
        val index = free[--freeCount]
        return Reserve.Taken(SocketTicket.of(index, generations[index]))
    }

    /** The cell a descriptor of this table is kept in: it closes once retired and its last sender left. */
    fun cellOf(fd: Int): DescriptorCell = DescriptorCell(fd, close)

    /** Publishes [held] in the slot its ticket reserved: senders find it from now on. */
    fun place(held: SocketSlot.Held): SocketSlot.Held {
        table.put(held.ticket.index, held)
        return held
    }

    /** Gives back a slot [reserve] took that nothing was published in; its ticket never names a socket. */
    fun release(ticket: SocketTicket) {
        generations[ticket.index] = (generations[ticket.index] + 1) and GENERATION_MASK
        free[freeCount++] = ticket.index
    }

    /**
     * The socket [ticket] names leaves the table, so no sender finds it again, and only then is its descriptor retired
     * ([DescriptorCell.retire]): it closes once the last sender inside leaves, and the loop never waits. The listener,
     * and a ticket no slot holds, are left as they are.
     */
    fun retire(ticket: SocketTicket): SocketSlot {
        val index = ticket.index
        if (index == 0) return SocketSlot.Empty
        val held =
            when (val slot = table.at(ticket)) {
                is SocketSlot.Held -> slot
                is SocketSlot.Empty -> return slot
            }
        table.put(index, SocketSlot.Empty)
        generations[index] = (generations[index] + 1) and GENERATION_MASK
        free[freeCount++] = index
        held.cell.retire()
        return held
    }

    private companion object {
        /** Generations wrap: a sender would have to hold a ticket across this many reuses of its slot to be fooled. */
        const val GENERATION_MASK = (1 shl 15) - 1
    }
}

/** A table of this listening socket in slot 0, with [slots] in all: its scope is its bound address, or the wildcard. */
internal fun NativeSocket.listenerTable(slots: Int = 1): SocketTable =
    SocketTable(SocketSlot.Held(SocketTicket.FIRST, cell, listenerScope(), pair().family()), capacity = slots)

/** Which datagrams this listening socket takes: its bound address's, or the wildcard's. */
internal fun NativeSocket.listenerScope(): SocketScope {
    val bound = local
    return if (bound.isWildcard()) SocketScope.Wildcard else SocketScope.Local(bound)
}
