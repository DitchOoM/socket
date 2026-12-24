package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.conn.LeftUnread
import com.ditchoom.quic.quiche.core.demux.WaitingBytes
import com.ditchoom.quic.quiche.core.observe.ServerCounts
import com.ditchoom.quic.quiche.core.sched.Entered
import kotlinx.coroutines.Runnable

/**
 * The offer of [connection] to the server's accepts, made with it. The connection is the offer's until an accept has it: one that nobody can
 * accept, or that ended with nothing to read while it waited, is given back here, which frees what it holds for readers.
 */
internal class ServerOffer(
    private val line: AcceptLine<CoreConnection>,
    private val connection: CoreConnection,
    private val counts: ServerCounts,
) : Runnable {
    private val ticket = line.ticket()

    /** What arrives for the connection while it waits: the loop tells it. */
    val arrivals: WaitingBytes get() = ticket.arrivals

    /** Offers it from its [seat]'s lane: an accept that resumes where it is resumed runs on a pool thread, never on the loop. */
    fun from(seat: HandlerSeat) {
        arrivals.begins()
        when (seat.offer(this)) {
            Entered.Entered -> Unit
            Entered.Refused -> givenBack(QuicError.NoError)
        }
    }

    override fun run() =
        when (line.offer(ticket, connection)) {
            LineOffer.Kept -> Unit
            LineOffer.Full -> {
                counts.lineRefused()
                givenBack(QuicError.ConnectionRefused)
            }
            LineOffer.Crowded -> crowded()
            LineOffer.Closed, LineOffer.Ended -> givenBack(QuicError.NoError)
        }

    /** Any thread, once: the connection ended and quiche's part of it is freed. What it received and nobody read still waits for an accept. */
    fun ended() =
        when (line.ends(ticket, connection.leftUnread())) {
            Settled.Left -> givenBack(QuicError.NoError)
            Settled.Crowded -> crowded()
            Settled.Stays, Settled.NotHere -> Unit
        }

    private fun crowded() {
        when (val left = connection.leftUnread()) {
            is LeftUnread.Held -> counts.endedUnkept(left.bytes)
            is LeftUnread.Nothing -> Unit
        }
        givenBack(QuicError.NoError)
    }

    private fun givenBack(error: QuicError) {
        arrivals.over()
        connection.abandon(error)
    }
}
