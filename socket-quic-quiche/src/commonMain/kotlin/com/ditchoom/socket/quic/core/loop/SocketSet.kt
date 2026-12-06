package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.loop.Nanos
import com.ditchoom.socket.quic.core.observe.LoopOnly
import com.ditchoom.socket.quic.core.observe.ServerCounts
import com.ditchoom.socket.quic.core.udp.Leases
import com.ditchoom.socket.quic.core.udp.OpenRefused
import com.ditchoom.socket.quic.core.udp.PathSocket
import com.ditchoom.socket.quic.core.udp.PlannerAnswer
import com.ditchoom.socket.quic.core.udp.PlannerAsk
import com.ditchoom.socket.quic.core.udp.Retired
import com.ditchoom.socket.quic.core.udp.Sibling
import com.ditchoom.socket.quic.core.udp.SocketPlanner
import com.ditchoom.socket.quic.core.udp.SocketScope
import com.ditchoom.socket.quic.core.udp.SocketTicket
import com.ditchoom.socket.quic.core.udp.ticket

/**
 * Opens and retires the sockets beside a server's listener, for its [SocketSet]. Loop thread, in the serve phase, after
 * every ready socket of the pass was read: the poller's set never changes under a wait's reports.
 */
internal interface SocketMaker {
    /** Opens a socket of [scope], adds it to [home]'s poller, reads it dry and only then publishes it to senders. */
    fun open(
        scope: SocketScope,
        parent: SocketTicket,
        home: SiblingHome,
    ): PlannerAnswer.ToOpen

    /** Takes the socket [ticket] names off [home]'s poller, reads it dry, takes it out of the table and retires its descriptor. */
    fun retire(
        ticket: SocketTicket,
        home: SiblingHome,
    )

    /** A stack that opens nothing beside its listener. */
    object None : SocketMaker {
        private val refused = PlannerAnswer.Refused(OpenRefused.NoSiblings)

        override fun open(
            scope: SocketScope,
            parent: SocketTicket,
            home: SiblingHome,
        ): PlannerAnswer.ToOpen = refused

        override fun retire(
            ticket: SocketTicket,
            home: SiblingHome,
        ) = Unit
    }
}

/**
 * Where a listener's siblings are watched and read: its endpoint's slots on its loop's poller. Only the loop thread, in
 * the serve phase, holds one: a socket joins or leaves the poller's set only there.
 */
internal interface SiblingHome {
    /** Watches [sibling] in a poller slot of its own, or throws what the poller refused (nothing is left watched). */
    fun watch(sibling: Sibling)

    /** Stops watching [sibling] and gives its slot back. */
    fun unwatch(sibling: Sibling)

    /** Reads what waits on [sibling] into the listener's demux. */
    fun readDry(sibling: Sibling)
}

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
