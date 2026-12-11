package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.LincheckBudget
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.test.Test

/**
 * A server's [SocketTable] as its senders and its loop use it: the loop alone opens and retires sockets beside the
 * listener (one slot, so a retired slot is reused at once), and senders look up the newest ticket a path holds or the
 * first one ever published, which goes stale. The audit: no call runs on a closed descriptor or on the socket of
 * another ticket (another generation of its slot); a sender that loses finds the listener; every retired descriptor
 * closes exactly once and no other ever does.
 */
class SocketTableLincheckTest {
    private val state = AtomicIntegerArray(FDS)
    private val ticketOf = AtomicIntegerArray(FDS)
    private val closes = AtomicIntegerArray(FDS)
    private val retired = AtomicIntegerArray(FDS)
    private val violations = AtomicInteger()
    private val newest = AtomicInteger(SocketTicket.FIRST.value)
    private val firstPublished = AtomicInteger(SocketTicket.FIRST.value)
    private val listener = SocketSlot.Held(SocketTicket.FIRST, DescriptorCell(LISTENER), SocketScope.Wildcard, 6)
    private val slots = SocketSlots(SocketTable(listener, capacity = 2)) { closed(it) }
    private val table = slots.table

    // The loop's own record of what it published, oldest first.
    private val live = ArrayDeque<Pair<SocketTicket, Int>>()
    private var nextFd = LISTENER + 1

    init {
        state.set(LISTENER, OPEN)
    }

    @Operation(nonParallelGroup = "loop")
    fun open() {
        if (nextFd == FDS) return
        val fd = nextFd++
        state.set(fd, OPEN)
        when (val published = slots.publish(fd, SocketScope.Wildcard, 6)) {
            is Publish.Placed -> {
                ticketOf.set(fd, published.held.ticket.value)
                live.addLast(published.held.ticket to fd)
                firstPublished.compareAndSet(SocketTicket.FIRST.value, published.held.ticket.value)
                newest.set(published.held.ticket.value)
            }
            // The kernel's descriptor would be closed by the maker; here it was never handed to a sender.
            is Publish.Full -> state.set(fd, NEVER)
        }
    }

    @Operation(nonParallelGroup = "loop")
    fun retireOldest() {
        val (ticket, fd) = live.removeFirstOrNull() ?: return
        retired.set(fd, 1)
        slots.retire(ticket)
    }

    @Operation
    fun sendNewest() = sendWith(SocketTicket(newest.get()))

    @Operation
    fun sendStale() = sendWith(SocketTicket(firstPublished.get()))

    @Validate
    fun validate() {
        check(violations.get() == 0) { "a call ran on a closed descriptor or another ticket's socket" }
        for (fd in LISTENER + 1 until FDS) {
            val expected = retired.get(fd)
            check(closes.get(fd) == expected) { "descriptor $fd closed ${closes.get(fd)} times" }
        }
        check(closes.get(LISTENER) == 0) { "the listener was closed" }
    }

    private fun sendWith(ticket: SocketTicket) {
        when (val slot = table.at(ticket)) {
            is SocketSlot.Held -> slot.cell.use({ fd -> audit(fd, ticket) }, { viaListener() }, { viaListener() })
            is SocketSlot.Empty -> viaListener()
        }
    }

    private fun viaListener() {
        listener.cell.use({ fd -> audit(fd, SocketTicket.FIRST) }, { }, { })
    }

    private fun audit(
        fd: Int,
        ticket: SocketTicket,
    ) {
        if (state.get(fd) != OPEN || ticketOf.get(fd) != ticket.value) violations.incrementAndGet()
    }

    private fun closed(fd: Int) {
        if (state.get(fd) != OPEN) violations.incrementAndGet()
        state.set(fd, CLOSED)
        closes.incrementAndGet(fd)
    }

    @Test
    fun aTicketReachesItsOwnOpenSocketOrTheListenerAndEveryRetiredOneClosesOnce() {
        ModelCheckingOptions()
            .sequentialSpecification(SocketTableSpec::class.java)
            .threads(3)
            .actorsPerThread(3)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(40))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))
            .check(this::class)
    }

    private companion object {
        const val LISTENER = 0
        const val FDS = 6
        const val NEVER = 0
        const val OPEN = 1
        const val CLOSED = 2
    }
}

class SocketTableSpec {
    fun open() = Unit

    fun retireOldest() = Unit

    fun sendNewest() = Unit

    fun sendStale() = Unit
}
