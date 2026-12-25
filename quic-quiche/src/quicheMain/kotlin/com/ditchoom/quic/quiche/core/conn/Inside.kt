package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.DeadlineFired
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Rearmable
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.ConnLife
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.life.PeerKnown
import com.ditchoom.quic.quiche.core.life.SpareId
import com.ditchoom.quic.quiche.core.path.CarryingSocket
import com.ditchoom.quic.quiche.core.path.MoveWanted
import com.ditchoom.quic.quiche.core.path.Need
import com.ditchoom.quic.quiche.core.path.Rebind
import com.ditchoom.quic.quiche.core.path.SecondHeld
import com.ditchoom.quic.quiche.core.path.SecondLoss
import com.ditchoom.quic.quiche.core.path.Served
import com.ditchoom.quic.quiche.core.path.SocketLoss
import com.ditchoom.quic.quiche.core.path.Want
import com.ditchoom.quic.quiche.core.path.WantCause
import com.ditchoom.quic.quiche.core.path.seenAs
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.tlsAlert
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.TrustFailure

/** What work running inside a connection may reach. One per connection, handed only to work that is inside. */
internal class Inside(
    private val c: ConnParts,
    private val clock: LoopClock,
    private val port: LoopPort<LoopWork, ConnEnd>,
    private val turn: Turn,
) {
    val streams: StreamTable = c.streams
    val slots: ConnSlots = c.slots
    private val life: ConnLife = c.life
    val datagrams: Datagrams = c.slots.datagrams

    fun now(): Nanos = clock.now()

    fun life(): Life = life.view()

    /** Writes the connection's whole flight recording, ring and operation trail, into [sink]. */
    fun dumpFlight(sink: TraceSink) = c.flight.dump(sink)

    /**
     * The close point of a close with [error]: with no error it is the connection's [ConnLife.noError] choice, else
     * immediate.
     */
    fun close(error: QuicError) =
        c.close(
            if (error is QuicError.NoError) life.noError else CloseChoice.Immediate(error),
            ConnEnd.ByLocal(error),
            clock.now(),
            CloseAsker.App,
        )

    /** The close point of a close that asks for [choice]. */
    fun close(
        choice: CloseChoice,
        by: CloseAsker = CloseAsker.App,
    ) = c.close(choice, ConnEnd.ByLocal(errorOf(choice)), clock.now(), by)

    /** The close point of a NO_ERROR close as the connection's configured close linger asks for it, whoever [by] asked. */
    fun closeAsConfigured(by: CloseAsker) = c.close(life.noError, ConnEnd.ByLocal(QuicError.NoError), clock.now(), by)

    /** The close point of the close its server asks for, as the connection's [ConnLife.noError] choice says. */
    fun closeForServer() = c.close(life.noError, ConnEnd.ServerClosed, clock.now(), CloseAsker.App)

    /**
     * A deadline on the connection's loop that runs [action] when an arming falls due; made once, re-armed in place.
     */
    fun rearmable(action: DeadlineFired): Rearmable = port.rearmable(action)

    /** Arms [deadline] for [due], in place of what it was armed for; allocates nothing. */
    fun arm(
        deadline: Rearmable,
        due: Nanos,
    ) = port.arm(deadline, due)

    /** Ends the connection with [end], now. */
    fun end(end: ConnEnd) = turn.finish(clock.now(), end)

    fun network(change: NetworkChange) = turn.network(clock.now(), change)

    /**
     * The client's socket is wanted on [wanted]'s address: it moves once the path from there can be probed. A closing
     * connection asks for no socket: quiche holds the close on the one it has. A want an open move already serves
     * asks nothing: asking again would throw that move away. Only a required want renews the silence ladder: an
     * optional one, the way back from a standby link, leaves the rung it owes.
     */
    fun moveWanted(wanted: MoveWanted) {
        when (life.view()) {
            is Life.Running -> Unit
            is Life.Closing, is Life.Over -> return
        }
        when (c.served(wanted)) {
            Served.Already -> return
            Served.Not -> Unit
        }
        when (wanted.need) {
            Need.Required -> c.renewRebinds(clock.now(), Rebind.To(wanted))
            Need.Optional, Need.Prompt -> Unit
        }
        when (c.want(clock.now(), wanted)) {
            Want.Moving, Want.Waiting, Want.Unconfirmed, Want.Skipped -> Unit
            Want.NoUsablePath -> end(ConnEnd.NoUsablePath)
        }
    }

    /**
     * The client's socket carries an address that is on another network now ([MoveWanted.asked] is [WantCause.Reopen]): the
     * report is a hint, so the connection probes the socket it has at once, and asks for a socket on a port of its own at the
     * same address, on that network, to move to once its path is validated. The socket it has carries until then, and
     * after: nothing closes it on this report. A move already open toward that address and network serves the want; one
     * the peer's spare ids or migration setting do not allow leaves the connection where it is.
     */
    fun reopen(wanted: MoveWanted) {
        when (life.view()) {
            is Life.Running -> Unit
            is Life.Closing, is Life.Over -> return
        }
        // Read before the report is taken: it says the network is there, which is not a datagram from the peer.
        val old = c.oldPath()
        turn.network(clock.now(), NetworkChange.Rehomed)
        when (c.reopens(wanted)) {
            Served.Already -> return
            Served.Not -> Unit
        }
        when (c.want(clock.now(), wanted.seenAs(old))) {
            Want.Moving, Want.Waiting, Want.Unconfirmed, Want.Skipped -> Unit
            // Never answered to an optional want: the old path works until its own end says otherwise.
            Want.NoUsablePath -> Unit
        }
    }

    /**
     * The route to the peer leaves from where the socket [ticket] names is, as [home] says: the network a move was asked for is no longer the
     * platform's, so a move held, or asked and not yet migrated to, is given up. One that landed meanwhile is the edge's to judge. Without a
     * socket [home] is where the next one is wanted.
     */
    fun stays(
        ticket: SocketTicket,
        home: MoveWanted,
    ) {
        when (life.view()) {
            is Life.Running -> Unit
            is Life.Closing, is Life.Over -> return
        }
        when (c.carryingSocket()) {
            is CarryingSocket.Open -> c.stays(clock.now(), ticket, home)
            is CarryingSocket.Gone ->
                when (c.served(home)) {
                    Served.Already -> c.renewRebinds(clock.now(), Rebind.To(home))
                    Served.Not -> moveWanted(home)
                }
        }
    }

    /** The client's path was read silent: its socket is wanted on a fresh port of [wanted]'s address, if still silent. */
    fun rebind(wanted: MoveWanted) = c.rebind(clock.now(), wanted)

    /** The client let its standby link go: a move toward it not yet carrying is given up. */
    fun unpinned() {
        c.unpinned(clock.now())
        c.flight.path(clock.now(), PathMark.Unpinned)
    }

    /** The network refused the first of the connection's datagrams it was handed: a handshake it denies ends now. */
    fun sendsRefused() =
        when (val verdict = c.accessStep()) {
            is AccessVerdict.NotDenied -> Unit
            is AccessVerdict.Denied -> {
                val denied = ConnEnd.AccessDenied(verdict.denial)
                c.closeHandshake(denied, clock.now())
                end(denied)
            }
        }

    /**
     * The client's carrying socket failed for good, as [fault] says. The connection lives on without a path: another socket is asked at
     * once, on the rebind ladder and at each network news, and only the idle timeout bounds the wait. It ends as [fault] only
     * where no other socket can ever carry it. Past its close point it asks for none, and what it still has to send goes out on the
     * second socket, if there is one ([com.ditchoom.quic.quiche.core.loop.Endpoint] ends it where there is none).
     */
    fun socketLost(fault: SocketFault) {
        when (life.view()) {
            is Life.Running -> Unit
            is Life.Closing -> return c.socketLostClosing(clock.now(), fault)
            is Life.Over -> return
        }
        when (c.socketLost(clock.now(), fault)) {
            SocketLoss.Replacing, SocketLoss.CarriedOn -> Unit
            SocketLoss.Final -> end(ConnEnd.SocketFailed(fault))
        }
    }

    /**
     * A refusal of a new socket ends nothing, with one exception: the carrying socket is gone and its io opens no other,
     * now or ever. An open that failed, whatever the system said, is asked again.
     */
    private fun endIfNoneCanCarry(why: MoveRefusal) =
        when (why) {
            is MoveRefusal.Unopened, is MoveRefusal.Unpinnable, is MoveRefusal.Pinned -> Unit
            is MoveRefusal.SocketLent, is MoveRefusal.NoSecond ->
                when (val socket = c.carryingSocket()) {
                    is CarryingSocket.Open -> Unit
                    is CarryingSocket.Gone -> end(ConnEnd.SocketFailed(socket.fault))
                }
        }

    /**
     * The client's loop refused the socket [ticket] it was asked for, as [why] says: the connection stays on its socket.
     * A refusal of an ask it no longer awaits changes nothing.
     */
    fun moveRefused(
        ticket: SocketTicket,
        why: MoveRefusal,
    ) {
        val held = c.openRefused(clock.now(), ticket)
        if (held == SecondHeld.Stale) return
        when (held) {
            // The report that asked for the socket was a hint: the old socket carries on and is probed at once.
            SecondHeld.LostReopen -> {
                c.reopenKept(clock.now())
                return
            }
            SecondHeld.Lost, SecondHeld.Stale -> Unit
        }
        c.flight.path(
            clock.now(),
            when (why) {
                is MoveRefusal.Unopened -> PathMark.OpenRefused
                is MoveRefusal.SocketLent -> PathMark.LentRefused
                is MoveRefusal.NoSecond -> PathMark.NoSecond
                is MoveRefusal.Unpinnable -> PathMark.Unpinnable
                is MoveRefusal.Pinned -> PathMark.PinnedRefused
            },
        )
        endIfNoneCanCarry(why)
    }

    /**
     * The client's loop lost the second socket [ticket] names: the move it served ends and the connection stays, back on
     * the old path if it had migrated to the lost one; one quiche will not take back ends, its address gone.
     */
    fun secondLost(ticket: SocketTicket) =
        when (c.secondLost(clock.now(), ticket)) {
            SecondLoss.MoveEnded, SecondLoss.MovedBack, SecondLoss.Stale -> Unit
            SecondLoss.NoPathBack -> end(ConnEnd.LocalAddressGone)
        }

    /** The client's loop closed the left socket [ticket] names, as [why] says: the flight records why. */
    fun leftClosed(
        ticket: SocketTicket,
        why: LeftEnd,
    ) = c.leftClosed(clock.now(), why)

    /** The client's loop promoted the second socket [ticket] names: the connection settles on it. */
    fun promoted(ticket: SocketTicket) = c.promoted(clock.now(), ticket)

    /** The client's loop opened a second socket, which leaves from [to]. */
    fun moved(to: MoveTo) {
        turn.moved(clock.now(), to)
        c.openAnswered(clock.now())
    }

    /** A client's first flight, held for its 0-RTT, may leave. */
    fun releaseFirstFlight() = turn.releaseFirstFlight()

    /** The ids the loop routed to this server connection. */
    fun issue(spare: List<SpareId>) = turn.issue(spare)

    /** A datagram that was copied because it arrived, from [from] on socket [on], while a caller was inside. */
    fun receiveCopy(
        bytes: NativeBytes,
        length: Int,
        from: PathKey,
        on: SocketTicket,
    ) {
        try {
            turn.receive(bytes, length, from, clock.now(), on)
        } finally {
            c.ingress.copyRead()
        }
    }

    /** Writes the connection's flight recording into [sink], in the trace grammar. */
    fun dump(sink: TraceSink) = turn.flight().dump(sink)

    /** A client's server passed its check after the handshake: output held for it leaves. */
    fun serverPassed(known: PeerKnown) = c.serverPassed(known)

    /** A client's check refused its server for [refusal]: the connection closes with it, the server told its TLS alert. */
    fun serverRefused(refusal: TrustFailure) =
        c.close(CloseChoice.Immediate(QuicError.CryptoError(refusal.tlsAlert)), ConnEnd.ServerCertificateRefused(refusal), clock.now())

    /** A client's check of its server outlasted the handshake's deadline: the connection ends as a handshake past it. */
    fun serverCheckOverdue() {
        val now = clock.now()
        val overdue = ConnEnd.HandshakeTimedOut(c.handshake.progress(now, c.slots.paths.read()))
        c.closeHandshake(overdue, now)
        end(overdue)
    }

    /** The connection's statistics, read now. */
    fun stats(): QuicStatsRead =
        c.slots.paths
            .stats()
            .also { c.slots.datagrams.counted(it) }

    /** What the connection waits on, seen now. */
    fun stallView(): StallView {
        val now = clock.now()
        return StallView(
            quiche = c.timer.quicheWait(),
            deadline = c.timer.armed(now),
            liveStreams = c.streams.liveStreams(),
            opensWaiting = c.streams.opensWaiting(),
            stats = stats(),
            flight = c.flight.tail(now),
        )
    }
}

/** The error the CONNECTION_CLOSE of [choice] carries. */
private fun errorOf(choice: CloseChoice): QuicError =
    when (choice) {
        is CloseChoice.Graceful -> QuicError.NoError
        is CloseChoice.Immediate -> choice.error
    }
