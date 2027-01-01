package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.DeadlineFired
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Rearmable
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.core.life.CloseChoice
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.ConnLife
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.life.SpareId
import com.ditchoom.quic.quiche.core.life.words
import com.ditchoom.quic.quiche.core.path.PathEvent
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.NativeBytes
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
    ) = c.close(choice, ConnEnd.ByLocal(choice.words().error), clock.now(), by)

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

    /** [event] happened to the connection's paths now; one that no path outlives ends the connection. */
    fun path(event: PathEvent) = turn.path(clock.now(), event)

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

    /** A client's first flight, held for its 0-RTT, may leave. */
    fun releaseFirstFlight() = turn.releaseFirstFlight()

    /** The ids the loop routed to this server connection. */
    fun issue(spare: List<SpareId>) = turn.issue(spare)

    /** A datagram that was copied because it arrived, from [from] on socket [on], while a caller was inside. */
    fun receiveCopy(
        bytes: NativeBytes,
        length: Int,
        from: PeerKey,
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
    fun serverPassed() = c.serverPassed()

    /** A client's check refused its server for [refusal]: the connection closes with it, the server told its TLS alert. */
    fun serverRefused(refusal: TrustFailure) =
        c.close(CloseChoice.Immediate(QuicError.CryptoError(refusal.tlsAlert)), ConnEnd.ServerCertificateRefused(refusal), clock.now())

    /** A server's check of its client refused it with [alert]: the connection closes with it, as a client refused in the handshake is, the client told the alert. */
    fun clientRefused(alert: QuicError.CryptoError) = c.close(CloseChoice.Immediate(alert), ConnEnd.ByLocal(alert), clock.now())

    /** A client's check of its server outlasted the handshake's deadline: the connection ends as a handshake past it. */
    fun serverCheckOverdue() {
        val now = clock.now()
        val overdue = ConnEnd.HandshakeTimedOut(c.handshake.progress(now, c.slots.paths.read()))
        c.closeHandshake(overdue, now)
        end(overdue)
    }

    /** The connection's statistics, read now, the socket that carries it being on [network]. */
    fun stats(network: NetworkId): QuicStatsRead =
        c.slots.paths
            .stats(network)
            .also { c.slots.datagrams.counted(it) }

    /** What the connection waits on, seen now. */
    fun stallView(): StallView {
        val now = clock.now()
        return StallView(
            quiche = c.timer.quicheWait(),
            deadline = c.timer.armed(now),
            liveStreams = c.streams.liveStreams(),
            opensWaiting = c.streams.opensWaiting(),
            stats = stats(NetworkId.Unidentified),
            flight = c.flight.tail(now),
        )
    }
}
