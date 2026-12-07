package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.loop.Nanos
import com.ditchoom.socket.quic.core.observe.LoopOnly
import com.ditchoom.socket.quic.core.observe.ServerCounts
import com.ditchoom.socket.quic.core.udp.Leases
import com.ditchoom.socket.quic.core.udp.PathSocket
import com.ditchoom.socket.quic.core.udp.PlannerAnswer
import com.ditchoom.socket.quic.core.udp.PlannerAsk
import com.ditchoom.socket.quic.core.udp.Retired
import com.ditchoom.socket.quic.core.udp.SiblingHome
import com.ditchoom.socket.quic.core.udp.SocketMaker
import com.ditchoom.socket.quic.core.udp.SocketPlanner
import com.ditchoom.socket.quic.core.udp.SocketTicket
import com.ditchoom.socket.quic.core.udp.ticket

/**
 * The sockets a server's listener holds beside itself, as the loop records them: its [planner] decides, its [maker]
 * acts, and this is the one place either is asked. Only the loop thread, in the serve phase.
 */
@LoopOnly
internal class SocketSet(
    private val planner: SocketPlanner,
    private val maker: SocketMaker,
    private val counts: ServerCounts = ServerCounts(),
) {
    private val sockets = ArrayList<PathSocket>()

    /** The sockets held beside the listener. */
    val size: Int get() = sockets.size

    /** Acts on what the planner asks through [home], at most [MAX_ASKS] times a pass, so a pass always ends. */
    fun plan(
        now: Nanos,
        home: SiblingHome,
    ) {
        repeat(MAX_ASKS) {
            when (val ask = planner.next(now)) {
                is PlannerAsk.Nothing -> return
                is PlannerAsk.Open -> planner.answered(ask, open(ask, now, home), now)
                is PlannerAsk.Retire -> {
                    retire(ask.ticket, home)
                    planner.answered(ask, PlannerAnswer.Left, now)
                }
            }
        }
    }

    /** The listener leaves its loop: every socket beside it retires first, as [Retired.ListenerClosed]. */
    fun leave(home: SiblingHome) {
        while (sockets.isNotEmpty()) {
            maker.retire(sockets.removeAt(sockets.size - 1).ticket(), home)
            counts.socketRetired()
        }
    }

    private fun open(
        ask: PlannerAsk.Open,
        now: Nanos,
        home: SiblingHome,
    ): PlannerAnswer.ToOpen {
        val answer = maker.open(ask.scope, ask.parent, home)
        when (answer) {
            is PlannerAnswer.Opened -> {
                sockets.add(PathSocket.Live(answer.ticket, Leases.NONE, now))
                counts.socketOpened()
            }
            is PlannerAnswer.Refused -> counts.socketRefused()
        }
        return answer
    }

    private fun retire(
        ticket: SocketTicket,
        home: SiblingHome,
    ) {
        for (i in sockets.indices) {
            if (sockets[i].ticket() != ticket) continue
            sockets.removeAt(i)
            maker.retire(ticket, home)
            counts.socketRetired()
            return
        }
    }

    private companion object {
        /** Asks one pass acts on; the rest wait for the next pass. */
        const val MAX_ASKS = 16
    }
}
