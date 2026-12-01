@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicSessionTicket
import com.ditchoom.socket.quic.core.observe.Published
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Where a client's session tickets stand against its check of the server. */
private sealed interface TicketStand {
    /** No verdict yet, and no ticket. */
    data object Unchecked : TicketStand

    /** No verdict yet; [ticket] arrived and waits for it. */
    class Held(
        val ticket: QuicSessionTicket,
    ) : TicketStand

    /** The server passed its check: tickets are published as they arrive. */
    data object Passed : TicketStand

    /** The server was refused, or the connection ended before a verdict: no ticket is ever published. */
    data object Refused : TicketStand
}

/**
 * A client's session tickets, published through [publish] only once its server passed its check: one that arrives
 * before the verdict is held, published on a pass and dropped on a refusal or any end before the verdict, so no ticket
 * of a server the client refused is kept or offered. The loop issues; the check's caller and the end decide.
 */
@Published
internal class TicketGate(
    private val publish: (QuicSessionTicket) -> Unit,
) {
    private val stand = AtomicReference<TicketStand>(TicketStand.Unchecked)

    /** Inside: the server issued [ticket]. Before a verdict the first is held; after a pass each is published. */
    fun issued(ticket: QuicSessionTicket) {
        while (true) {
            when (val now = stand.load()) {
                is TicketStand.Unchecked -> if (stand.compareAndSet(now, TicketStand.Held(ticket))) return
                is TicketStand.Passed -> return publish(ticket)
                is TicketStand.Held, is TicketStand.Refused -> return
            }
        }
    }

    /** The server passed its check: a held ticket is published, and every later one as it arrives. */
    fun passed() {
        while (true) {
            when (val now = stand.load()) {
                is TicketStand.Unchecked -> if (stand.compareAndSet(now, TicketStand.Passed)) return
                is TicketStand.Held -> if (stand.compareAndSet(now, TicketStand.Passed)) return publish(now.ticket)
                is TicketStand.Passed, is TicketStand.Refused -> return
            }
        }
    }

    /** The server was refused, or the connection ended: unless it passed first, no ticket is published, held or later. */
    fun refused() {
        while (true) {
            when (val now = stand.load()) {
                is TicketStand.Unchecked, is TicketStand.Held -> if (stand.compareAndSet(now, TicketStand.Refused)) return
                is TicketStand.Passed, is TicketStand.Refused -> return
            }
        }
    }
}
