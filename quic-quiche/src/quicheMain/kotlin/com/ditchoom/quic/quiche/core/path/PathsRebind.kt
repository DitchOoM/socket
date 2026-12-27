@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: a silent path's rebinds are decided here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.io.loop.since
import com.ditchoom.quic.quiche.PeerMigrationPermission
import com.ditchoom.quic.quiche.connPeerMigrationPermission
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.udp.SocketPin

/** Whether a connection's handshake lets it move (RFC 9000 §9): only once it is confirmed. */
internal enum class MoveGate { Shut, Open }

/**
 * Whether a client has a move open: a second socket asked of the loop and not answered, being probed or stranded, or a
 * socket waiting for a spare id; or landing, quiche migrated and the loop's promotion awaited, which is past giving up.
 */
internal enum class Moving { Settled, Open, Landing }

/** What a rebind came to. */
internal enum class Rebound {
    /** A second socket was asked on a fresh port. */
    Asked,

    /** The path the edge read silent answered again, or another one carries since: nothing moves. */
    Stale,

    /** A move is open, from its ask on: it serves the silence, and nothing more is asked. */
    Served,

    /** The ladder's last ask was too recent: the rebind is owed when its rung falls due, if the path is still silent. */
    Held,

    /** The handshake is unconfirmed, the peer has not said whether it allows a move, or no spare id is held: later. */
    Deferred,

    /** The peer forbade migration: no rebind is asked while it holds. */
    Forbidden,

    /** No rung was due. */
    Rested,

    /** The carrying path answered while the move a rebind asked for was open: the move is given up. */
    GaveUp,
}

/** Whether the open move is one a silence's rebind or a late answer asked for, and so given up once the path answers. */
private enum class Owner { Monitor, Rebind, Early }

/** Whether a rebind goes toward a standby link the ladder did not owe a rung toward, or as the ladder stands. */
private enum class Toward {
    NewStandby,
    AsBefore,
    ;

    /** When its rung falls due: at [now] for a new standby link, else when the ladder says ([due]). */
    fun due(
        due: Nanos,
        now: Nanos,
    ): Nanos =
        when (this) {
            NewStandby -> now
            AsBefore -> due
        }
}

/** Whether a late answer may ask another network. */
private sealed interface Early {
    data object Ready : Early

    /** Asked before: again from [due] on, the ask after that one [gap] later. */
    class After(
        val due: Nanos,
        val gap: Span,
    ) : Early
}

/** Where the last rebind asked to go, while its move is open. */
private sealed interface Flight {
    data object None : Flight

    class Toward(
        val wanted: MoveWanted,
    ) : Flight
}

/** Whether a move was open at the last look, so its end is told to the edge once. */
private enum class Busy { No, Yes }

/** Whether a client without a socket may spend the last spare id it holds on the network it lost it on. */
private sealed interface LastId {
    /** It may: a socket carries, or the network has been in the news since it went. */
    data object Free : LastId

    /** Not before [until]: the news of the change that took the socket may name another network, which no id could reach then. */
    class Kept(
        val until: Nanos,
    ) : LastId
}

/** What the ladder's last ask came to, as far as it says what another one costs. */
private enum class LastAsk {
    /** None yet, or a socket was opened for it: probing a path from one takes a connection id of the peer's. */
    Costs,

    /** No socket was opened: the ask took nothing. */
    Free,
}

/** Whether another attempt can be made in place of one that has not answered. */
internal enum class Another {
    /** An id is held for it. */
    Possible,

    /** No id is held, or only the last one, kept for the network the next news names: the attempt that stands is all there is. */
    NoId,
}

/**
 * The rebinds a client's silent path asks for. The edge asks once the path goes silent ([asked]), naming the address the
 * route leaves from; the path's news is read again first, so evidence the connection has since answered is not acted
 * on. While the path stays silent the ask is repeated on a ladder whose rungs wait [FIRST_WAIT] doubling to
 * [LONGEST_WAIT], and after that one [RARE_WAIT] apart; the ladder is kept when the path answers, so the next silence waits out what is left of the last
 * rung, and only network news, or a move the monitor asked for, starts it again at the first wait. Nothing more is
 * asked while a move is open ([moving]), which it is from the ask on. The carrying path answering while a
 * rebind's move is still open gives that move up: it was loss, not a dead path, and migrating would only restart the
 * path's recovery. A path the peer was not heard on yet has not answered: quiche may just have gone back to the dead one,
 * so it neither gives a move up nor rests the ladder. Every ask goes through [MoveHold.moveNow], the one way a client's
 * socket moves; a move the connection cannot make leaves it on the socket it has. Inside the connection only.
 */
@Confined
internal class Rebinds(
    private val q: QuicheConnRef,
    private val silence: PathSilence,
    private val hold: MoveHold,
    private val moving: () -> Moving,
    private val giveUp: () -> Unit,
) {
    private var ladder: Ladder = Ladder.Fresh

    /** Beside the ladder, so an early ask never delays or climbs a silence's. */
    private var early: Early = Early.Ready
    private var owner = Owner.Monitor
    private var busy = Busy.No
    private var lastId: LastId = LastId.Free
    private var lastAsk = LastAsk.Costs
    private var flight: Flight = Flight.None

    /** The edge read the path silent and asks at [now] for a fresh port where [wanted] says. */
    fun asked(
        now: Nanos,
        wanted: MoveWanted,
        gate: MoveGate,
    ): Rebound {
        when (silence.now()) {
            is PathNews.Answering -> {
                ladder = rest(ladder)
                return Rebound.Stale
            }
            is PathNews.Unheard -> return Rebound.Stale
            is PathNews.Late -> return askedLate(now, wanted, gate)
            is PathNews.Silent -> Unit
        }
        // The move an answer already late asked for goes there too: it is not begun again.
        if (owner == Owner.Early && servedBy(flight, wanted) == Served.Already && inFlight() == Busy.Yes) {
            ladder = Ladder.Owed(wanted.afterRung(), now + FIRST_WAIT.nanos, Span(FIRST_WAIT.nanos * 2), FIRST_WAIT)
            owner = Owner.Rebind
            return Rebound.Served
        }
        val toward = towardOf(wanted, ladder)
        val owed =
            when (val was = ladder) {
                is Ladder.Fresh -> Ladder.Owed(wanted, now, FIRST_WAIT, NO_WAIT)
                is Ladder.Rested -> Ladder.Owed(wanted, toward.due(later(was.due, now), now), decayed(was.gap, now.since(was.due)), NO_WAIT)
                is Ladder.Owed -> Ladder.Owed(wanted, toward.due(was.due, now), was.gap, was.wait)
                is Ladder.Blocked -> Ladder.Owed(wanted, now, was.gap, NO_WAIT)
            }
        ladder = owed
        when (toward) {
            // A standby link newly asked for replaces a move toward the default route still open; a landing still waits.
            Toward.NewStandby -> if (moving() == Moving.Landing) return Rebound.Served
            Toward.AsBefore -> if (inFlight() == Busy.Yes) return Rebound.Served
        }
        if (now < owed.due) return Rebound.Held
        return fire(now, owed, owed.wanted, gate)
    }

    /** The carrying socket is gone at [now]: the last spare id is kept a while for the network the news of it names. */
    fun keepLastId(now: Nanos) {
        lastId = LastId.Kept(now + LAST_ID_WAIT.nanos)
    }

    /**
     * The carrying socket is gone at [now]: another is wanted where [wanted] says, at once, and again on the ladder from its
     * first wait. A move already open serves it.
     */
    fun socketGone(
        now: Nanos,
        wanted: MoveWanted,
        gate: MoveGate,
    ): Rebound {
        val owed = Ladder.Owed(wanted, now, FIRST_WAIT, NO_WAIT)
        ladder = owed
        return if (inFlight() == Busy.Yes) Rebound.Served else fire(now, owed, wanted, gate)
    }

    /**
     * No socket carries, and the system said something at [now] that names no other network: one may be had again. Where the last ask was
     * refused, the next one leaves now, a first wait after that one at the soonest; the ladder's own waits go on growing. Where the last ask
     * had a socket the ladder is left alone: the next one may cost a connection id, of which there are few and which only a peer that is
     * heard can replace.
     */
    fun spoke(now: Nanos) {
        val owed =
            when (val was = ladder) {
                is Ladder.Fresh, is Ladder.Rested, is Ladder.Blocked -> return
                is Ladder.Owed -> was
            }
        when (lastAsk) {
            LastAsk.Costs -> return
            LastAsk.Free -> Unit
        }
        val asked = owed.due + -owed.wait.nanos
        val due = later(now, asked + FIRST_WAIT.nanos)
        if (due < owed.due) ladder = Ladder.Owed(owed.wanted, due, owed.gap, Span(due - asked))
    }

    /** A socket carries again. */
    fun carried() {
        lastId = LastId.Free
    }

    /** Whether an attempt that has not answered may be given up for another one. */
    fun another(): Another =
        when (q.api.connAvailableDcids(q.handle)) {
            0L -> Another.NoId
            1L ->
                when (lastId) {
                    is LastId.Free -> Another.Possible
                    is LastId.Kept -> Another.NoId
                }
            else -> Another.Possible
        }

    /**
     * An answer is late at [now], and the other network [wanted] names is asked beside the path, which keeps carrying. It
     * is asked only there, with no move open, no sooner than [early] lets the next one, and with a spare id
     * left over for a move the monitor may want. Nothing is owed for one not asked: the path's silence asks for itself.
     */
    private fun askedLate(
        now: Nanos,
        wanted: MoveWanted,
        gate: MoveGate,
    ): Rebound {
        when (wanted.pin) {
            is SocketPin.Default -> return Rebound.Held
            is SocketPin.Network -> Unit
        }
        if (inFlight() == Busy.Yes) return Rebound.Served
        val gap =
            when (val was = early) {
                is Early.Ready -> FIRST_WAIT
                is Early.After -> if (now < was.due) return Rebound.Held else decayed(was.gap, now.since(was.due))
            }
        if (q.api.connAvailableDcids(q.handle) <= RESERVED_IDS) return Rebound.Held
        when (q.api.connPeerMigrationPermission(q.handle)) {
            is PeerMigrationPermission.Permitted -> if (gate == MoveGate.Shut) return Rebound.Deferred
            is PeerMigrationPermission.NotYetNegotiated -> return Rebound.Deferred
            is PeerMigrationPermission.Forbidden -> return Rebound.Forbidden
        }
        early = Early.After(now + gap.nanos, Span(minOf(gap.nanos * 2, LONGEST_WAIT.nanos)))
        move(now, wanted, Owner.Early)
        return Rebound.Asked
    }

    private fun servedBy(
        flight: Flight,
        wanted: MoveWanted,
    ): Served =
        when (flight) {
            is Flight.None -> Served.Not
            is Flight.Toward -> flight.wanted.serves(wanted)
        }

    /** Whether [wanted] is a standby link the [ladder] did not owe a rung toward: news, asked at once. */
    private fun towardOf(
        wanted: MoveWanted,
        ladder: Ladder,
    ): Toward =
        when (wanted.pin) {
            is SocketPin.Default -> Toward.AsBefore
            is SocketPin.Network ->
                when (ladder) {
                    is Ladder.Fresh, is Ladder.Rested -> Toward.NewStandby
                    is Ladder.Owed -> if (wanted.pin.sameAs(ladder.wanted.pin)) Toward.AsBefore else Toward.NewStandby
                    is Ladder.Blocked -> if (wanted.pin.sameAs(ladder.wanted.pin)) Toward.AsBefore else Toward.NewStandby
                }
        }

    /**
     * Each serve at [now]: the path answering rests the ladder, and gives up a rebind's move that is still open, as the
     * silence it answered is gone; a rung due while the path is silent and no move is open is asked, and the next one
     * waits twice as long.
     */
    fun step(
        now: Nanos,
        gate: MoveGate,
    ): Rebound {
        settle()
        if (owner != Owner.Monitor && silence.now() is PathNews.Answering) {
            when (moving()) {
                Moving.Open -> {
                    // The carrying path proved the rebind needless: the next one waits twice as long again.
                    if (owner == Owner.Rebind) ladder = wasted(ladder)
                    giveUp()
                    settle()
                    return Rebound.GaveUp
                }
                // Nothing open to give up, or a landing quiche already made.
                Moving.Settled, Moving.Landing -> Unit
            }
        }
        when (silence.now()) {
            is PathNews.Answering -> {
                ladder = rest(ladder)
                return Rebound.Rested
            }
            is PathNews.Unheard, is PathNews.Late -> return Rebound.Rested
            is PathNews.Silent -> Unit
        }
        val owed =
            when (val was = ladder) {
                is Ladder.Fresh, is Ladder.Rested -> return Rebound.Rested
                is Ladder.Owed -> was
                is Ladder.Blocked ->
                    when (blocked(gate)) {
                        Blocked.Still -> return Rebound.Rested
                        Blocked.NoMore -> Ladder.Owed(was.wanted, now, was.gap, NO_WAIT)
                    }
            }
        if (inFlight() == Busy.Yes || now < owed.due) return Rebound.Rested
        return fire(now, owed, owed.wanted.unnamed(), gate)
    }

    /** The connection asked its loop for a second socket, whoever wanted it: a move is open. */
    fun opening() {
        busy = Busy.Yes
    }

    /** The loop refused an open at [now]: as [answered], and the ask took no connection id. */
    fun refused(now: Nanos) {
        lastAsk = LastAsk.Free
        answered(now)
    }

    /**
     * The loop answered an open at [now] with its second socket, followed or declined, or refused it, or never answered and the ask was
     * given up: the next rung waits from here, since the open may have taken longer than the wait.
     */
    fun answered(now: Nanos) {
        settle()
        when (val was = ladder) {
            is Ladder.Fresh, is Ladder.Rested, is Ladder.Blocked -> Unit
            is Ladder.Owed ->
                if (was.wait.nanos > 0L) ladder = Ladder.Owed(was.wanted, later(was.due, now + was.wait.nanos), was.gap, was.wait)
        }
    }

    /**
     * The standby link was let go: a rung owed toward it is owed no more, and the next silence asks the default route.
     */
    fun unpinned() {
        when (owedToward()) {
            is SocketPin.Default -> Unit
            is SocketPin.Network -> ladder = rest(ladder)
        }
    }

    /** The standby link was let go at [now] while no socket carries: a rung owed toward it is owed where [instead] says, now. */
    fun unpinned(
        now: Nanos,
        instead: MoveWanted,
    ) {
        when (owedToward()) {
            is SocketPin.Default -> Unit
            is SocketPin.Network -> ladder = Ladder.Owed(instead, now, FIRST_WAIT, NO_WAIT)
        }
    }

    /** How the socket of the rung owed is pinned; on the default route when none is owed. */
    private fun owedToward(): SocketPin =
        when (val was = ladder) {
            is Ladder.Fresh, is Ladder.Rested -> SocketPin.Default
            is Ladder.Owed -> was.wanted.pin
            is Ladder.Blocked -> was.wanted.pin
        }

    /** The connection is closing: nothing more is owed, asked or woken for. */
    fun stop() {
        ladder = rest(ladder)
        owner = Owner.Monitor
    }

    /**
     * News at [now] that a rebind may now go elsewhere, or succeed where it failed: the ladder starts again at its first
     * wait, [first], toward [bind]'s address when the news names one.
     */
    fun renewed(
        now: Nanos,
        bind: Rebind,
        first: Span = FIRST_WAIT,
    ) {
        // A move the monitor asked for replaces the rebind's, and is not the rebind's to give up.
        if (bind is Rebind.To) owner = Owner.Monitor
        lastId = LastId.Free
        early = Early.Ready
        ladder =
            when (val was = ladder) {
                is Ladder.Fresh, is Ladder.Rested -> Ladder.Fresh
                is Ladder.Owed ->
                    when (bind) {
                        is Rebind.Same -> Ladder.Owed(was.wanted, now + first.nanos, Span(FIRST_WAIT.nanos * 2), first)
                        // The news asks for its own socket: the ladder's rung is the one after it.
                        is Rebind.To -> Ladder.Owed(bind.wanted, now + FIRST_WAIT.nanos, Span(FIRST_WAIT.nanos * 2), FIRST_WAIT)
                    }
                is Ladder.Blocked ->
                    when (bind) {
                        is Rebind.Same -> was
                        is Rebind.To -> Ladder.Blocked(bind.wanted, now, FIRST_WAIT)
                    }
            }
    }

    /** The route is at [now] where [home] says: a rung owed elsewhere on the default route is owed there, as at any news. */
    fun stays(
        now: Nanos,
        home: MoveWanted,
    ) {
        val owed =
            when (val was = ladder) {
                is Ladder.Fresh, is Ladder.Rested -> return
                is Ladder.Owed -> was.wanted
                is Ladder.Blocked -> was.wanted
            }
        if (owed.elsewhere(home) == Elsewhere.Yes) renewed(now, Rebind.To(home))
    }

    /** Offers the time the next rung falls due, only while it could be asked: the path silent, no move open. */
    fun offerWake(sink: WakeSink) {
        val owed =
            when (val was = ladder) {
                is Ladder.Fresh, is Ladder.Rested, is Ladder.Blocked -> return
                is Ladder.Owed -> was
            }
        if (silence.now() is PathNews.Silent && inFlight() == Busy.No) sink.offer(owed.due)
    }

    private fun inFlight(): Busy =
        when (moving()) {
            Moving.Open, Moving.Landing -> Busy.Yes
            Moving.Settled -> Busy.No
        }

    /** A move that was open and is now ended, landed or not: the next one is the monitor's until a rebind asks. */
    private fun settle() {
        val now = inFlight()
        if (busy == Busy.Yes && now == Busy.No) {
            owner = Owner.Monitor
            flight = Flight.None
        }
        busy = now
    }

    /** The rung of [owed] is asked at [now], where [wanted] says; once asked, the next falls due its gap later and waits twice as long after it. */
    private fun fire(
        now: Nanos,
        owed: Ladder.Owed,
        wanted: MoveWanted,
        gate: MoveGate,
    ): Rebound {
        when (q.api.connPeerMigrationPermission(q.handle)) {
            is PeerMigrationPermission.Permitted -> Unit
            is PeerMigrationPermission.NotYetNegotiated -> return deferred(now, owed)
            is PeerMigrationPermission.Forbidden -> {
                // Asked once per silence: the peer's answer does not change while the connection lives.
                ladder = rest(owed)
                return Rebound.Forbidden
            }
        }
        val spares = q.api.connAvailableDcids(q.handle)
        if (gate == MoveGate.Shut || spares == 0L) return deferred(now, owed)
        if (spares == 1L && wanted.pin is SocketPin.Default) {
            when (val last = lastId) {
                is LastId.Free -> Unit
                is LastId.Kept ->
                    if (now < last.until) {
                        ladder = Ladder.Owed(owed.wanted, last.until, owed.gap, owed.wait)
                        return Rebound.Held
                    }
            }
        }
        ladder = Ladder.Owed(owed.wanted.afterRung(), now + owed.gap.nanos, longer(owed.gap), owed.gap)
        move(now, wanted, Owner.Rebind)
        return Rebound.Asked
    }

    private fun move(
        now: Nanos,
        wanted: MoveWanted,
        by: Owner,
    ) {
        lastAsk = LastAsk.Costs
        hold.moveNow(now, wanted)
        flight = Flight.Toward(wanted)
        owner = by
    }

    private enum class Blocked { Still, NoMore }

    /** Whether what kept a rung from being asked still does ([deferred]). */
    private fun blocked(gate: MoveGate): Blocked =
        when {
            gate == MoveGate.Shut || q.api.connAvailableDcids(q.handle) == 0L -> Blocked.Still
            q.api.connPeerMigrationPermission(q.handle) is PeerMigrationPermission.NotYetNegotiated -> Blocked.Still
            else -> Blocked.NoMore
        }

    /** A rung that could not be asked yet: asked at the serve that finds it can be, the ladder not climbed. */
    private fun deferred(
        now: Nanos,
        owed: Ladder.Owed,
    ): Rebound {
        ladder = Ladder.Blocked(owed.wanted, now, owed.gap)
        return Rebound.Deferred
    }

    companion object {
        /** The ladder's first wait: 250 ms. */
        val FIRST_WAIT = Span(250_000_000L)

        /** Spare ids an answer merely late leaves alone: one, for a move the monitor or a silence wants. */
        const val RESERVED_IDS = 1L

        /** The ladder's longest doubled wait: 60 s. */
        val LONGEST_WAIT = Span(60_000_000_000L)

        /**
         * The wait past the ladder's top: 5 min. A connection without an idle timeout may be without a path for days, and only network
         * news is worth more than this rare try.
         */
        val RARE_WAIT = Span(300_000_000_000L)

        /**
         * How long the last spare id is kept for the news of another network once the socket went: 2 s. The change that took the socket
         * and the news of it come together; without any, the network is as it was, and the id is spent on it.
         */
        val LAST_ID_WAIT = Span(2_000_000_000L)

        private val NO_WAIT = Span(0L)
    }
}
