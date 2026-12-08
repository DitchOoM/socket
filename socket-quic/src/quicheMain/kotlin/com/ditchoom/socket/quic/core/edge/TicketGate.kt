@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.conn.ChainSource
import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.session.QuicSessionTicket
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Whether a client's tickets wait for its check of the server after the handshake, or are published as they arrive. */
internal enum class TicketWait { ForTheCheck, None }

/** A client's tickets wait for the check exactly where one reads the server's chain after the handshake ([source]). */
internal fun ticketWaitOf(source: ChainSource): TicketWait =
    when (source) {
        is ChainSource.Copied -> TicketWait.ForTheCheck
        is ChainSource.NotAsked -> TicketWait.None
    }

/** Where a client's session tickets stand against its check of the server. */
private sealed interface TicketStand {
    /** No verdict yet, and no ticket. */
    data object Unchecked : TicketStand

    /** No verdict yet; [ticket] arrived and waits for it. */
    class Held(
        val ticket: QuicSessionTicket,
    ) : TicketStand

    /** The server passed its check, or none follows the handshake: tickets are published as they arrive. */
    data object Passed : TicketStand

    /** The server was refused: no ticket is ever published. */
    data object Refused : TicketStand
}

/**
 * A client's session tickets, published through [publish] only once its server passed the check that [wait] says
 * follows the handshake: one that arrives before the verdict is held, published on a pass and dropped on a refusal, and
 * never published without a pass, so no ticket of a server the client refused is kept or offered. The loop issues; the
 * check's caller decides.
 */
@Published
internal class TicketGate(
    wait: TicketWait,
    private val publish: (QuicSessionTicket) -> Unit,
) {
    private val stand =
        AtomicReference(
            when (wait) {
                TicketWait.ForTheCheck -> TicketStand.Unchecked
                TicketWait.None -> TicketStand.Passed
            },
        )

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

    /** The server was refused: no ticket is published, held or later. */
    fun refused() {
        while (true) {
            when (val now = stand.load()) {
                is TicketStand.Unchecked, is TicketStand.Held -> if (stand.compareAndSet(now, TicketStand.Refused)) return
                is TicketStand.Passed, is TicketStand.Refused -> return
            }
        }
    }
}
