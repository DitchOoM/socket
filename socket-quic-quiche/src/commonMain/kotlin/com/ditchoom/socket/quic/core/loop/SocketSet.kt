package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.loop.Nanos
import com.ditchoom.socket.quic.core.observe.LoopOnly
import com.ditchoom.socket.quic.core.udp.Leases
import com.ditchoom.socket.quic.core.udp.OpenRefused
import com.ditchoom.socket.quic.core.udp.PathSocket
import com.ditchoom.socket.quic.core.udp.PlannerAnswer
import com.ditchoom.socket.quic.core.udp.PlannerAsk
import com.ditchoom.socket.quic.core.udp.Retired
import com.ditchoom.socket.quic.core.udp.SocketPlanner
import com.ditchoom.socket.quic.core.udp.SocketScope
import com.ditchoom.socket.quic.core.udp.SocketTicket
import com.ditchoom.socket.quic.core.udp.ticket

/**
 * Opens and retires the sockets beside a server's listener, for its [SocketSet]. Loop thread, in the serve phase, after
 * every ready socket of the pass was read: the poller's set never changes under a wait's reports.
 */
internal interface SocketMaker {
    /** Opens a socket of [scope], adds it to the poller, reads it dry and only then publishes it to senders. */
    fun open(
        scope: SocketScope,
        parent: SocketTicket,
    ): PlannerAnswer.ToOpen

    /** Takes the socket [ticket] names off the poller and out of the table, and retires its descriptor. */
    fun retire(ticket: SocketTicket)

    /** A stack that opens nothing beside its listener. */
    object None : SocketMaker {
        private val refused = PlannerAnswer.Refused(OpenRefused.NoSiblings)

        override fun open(
            scope: SocketScope,
            parent: SocketTicket,
        ): PlannerAnswer.ToOpen = refused

        override fun retire(ticket: SocketTicket) = Unit
    }
}

/**
 * The sockets a server's listener holds beside itself, as the loop records them: its [planner] decides, its [maker]
 * acts, and this is the one place either is asked. Only the loop thread, in the serve phase.
 */
@LoopOnly
internal class SocketSet(
    private val planner: SocketPlanner,
    private val maker: SocketMaker,
) {
    private val sockets = ArrayList<PathSocket>()

    /** The sockets held beside the listener. */
    val size: Int get() = sockets.size

    /** Acts on what the planner asks, at most [MAX_ASKS] times a pass, so a pass always ends. */
    fun plan(now: Nanos) {
        repeat(MAX_ASKS) {
            when (val ask = planner.next(now)) {
                is PlannerAsk.Nothing -> return
                is PlannerAsk.Open -> planner.answered(ask, open(ask, now), now)
                is PlannerAsk.Retire -> {
                    retire(ask.ticket)
                    planner.answered(ask, PlannerAnswer.Left, now)
                }
            }
        }
    }

    /** The listener leaves its loop: every socket beside it retires first, as [Retired.ListenerClosed]. */
    fun leave() {
        while (sockets.isNotEmpty()) maker.retire(sockets.removeAt(sockets.size - 1).ticket())
    }

    private fun open(
        ask: PlannerAsk.Open,
        now: Nanos,
    ): PlannerAnswer.ToOpen {
        val answer = maker.open(ask.scope, ask.parent)
        when (answer) {
            is PlannerAnswer.Opened -> sockets.add(PathSocket.Live(answer.ticket, Leases.NONE, now))
            is PlannerAnswer.Refused -> Unit
        }
        return answer
    }

    private fun retire(ticket: SocketTicket) {
        for (i in sockets.indices) {
            if (sockets[i].ticket() != ticket) continue
            sockets.removeAt(i)
            maker.retire(ticket)
            return
        }
    }

    private companion object {
        /** Asks one pass acts on; the rest wait for the next pass. */
        const val MAX_ASKS = 16
    }
}
