package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Nanos
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.path.MoveWanted
import com.ditchoom.quic.quiche.core.path.NetworkChange
import com.ditchoom.quic.quiche.core.path.PathCommand
import com.ditchoom.quic.quiche.core.path.PathEvent
import com.ditchoom.quic.quiche.core.path.PathEvents
import com.ditchoom.quic.quiche.core.path.PathFacts
import com.ditchoom.quic.quiche.core.path.PathHome
import com.ditchoom.quic.quiche.core.path.PathMark
import com.ditchoom.quic.quiche.core.path.PathStage
import com.ditchoom.quic.quiche.core.path.QuicheFacts
import com.ditchoom.quic.quiche.core.udp.SocketTicket

// What a test hands a connection as if the edge or the loop had: one [PathEvent] each.

internal fun networkWork(change: NetworkChange) = PathWork(PathEvent.Reported(change))

internal fun moveWantedWork(wanted: MoveWanted) = PathWork(PathEvent.Wanted(wanted))

internal fun reopenWork(wanted: MoveWanted) = PathWork(PathEvent.WantedAnew(wanted))

internal fun staysWork(
    ticket: SocketTicket,
    home: MoveWanted,
) = PathWork(PathEvent.RouteHome(ticket, home))

internal fun rebindWork(wanted: MoveWanted) = PathWork(PathEvent.NotAnswering(wanted))

/** What a silence watch reads of [api], as in a connection. */
internal fun silenceFactsOf(api: QuicheApi): PathFacts =
    QuicheConnRef(api, QuicheConn(1L)).let { QuicheFacts(it, PathEvents(it, leakedMemory())) }

/** A connection past its handshake that keeps what its flight would record. */
internal class QuietHome : PathHome {
    val marks = ArrayList<PathMark>()

    override val stage = PathStage.Confirmed
    override val dataHanded = 0L
    override val writesWaiting: Int get() = 0
    override val pings = 0L
    override val readsWaiting = 0
    override val handedUp = 0L

    override fun run(
        now: Nanos,
        command: PathCommand.OfConnection,
    ) {
        if (command is PathCommand.Mark) marks += command.mark
    }
}
