@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: every Paths variant lives in one.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.MigrateOutcome
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.PeerMigrationPermission
import com.ditchoom.quic.quiche.ProbeOutcome
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.connPeerMigrationPermission
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.life.PeerAddress
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.sansio.SystemEntropy

/**
 * A client's paths. A move is made before it breaks: the new endpoint's socket opens beside the carrying one and its path
 * is probed (RFC 9000 §8.2) with datagrams of at most 1200 bytes; once it validates, quiche migrates, and the connection
 * settles there when the loop says it promoted the socket. A move refused, lost or failing while the old path answers
 * ends with the connection where it was; a socket lost before its promotion takes quiche back to the old path.
 */
@Confined
internal class ClientPaths(
    private val q: QuicheConnRef,
    /** The path the connection was opened on: its send info and statistics. */
    val opened: SinglePath,
    private val factory: BufferFactory,
    ids: IdIssuer,
    random: SystemEntropy,
    free: (QuicheRecvInfo, Made) -> Unit,
    ask: (SocketAsk) -> Unit,
    val silence: PathSilence,
) {
    private val state = MoveState(q.firstMove(opened))
    private var move: Move
        get() = state.move
        set(value) = state.stands(value)
    private val events = PathEvents(q, factory)
    private val peer = TowardPeer(q, opened)
    private val ears = PeerHearing(q)
    private val costs = MoveCosts(q, peer, ids, random, factory, free, ask)
    private val landings = MoveLandings(peer, costs, silence)
    private val validation = MoveValidation(q, state, events, peer, ears, costs, silence)

    /**
     * Where the socket is wanted, and whether it waits to move there; a new move gives up an unfinished one first, and
     * names its socket with the next ticket. From the ask on the move is open ([Move.Asked]). A landing is never given
     * up: the move waits until the loop promoted or lost its socket.
     */
    val hold =
        MoveHold(q, ears) { at, wanted ->
            when (val now = move) {
                is Move.Landing -> Opening.AfterLanding
                is Move.Settled -> ask(at, now.on, wanted)
                // Before the new socket's open is asked, so no promotion of the old probe can follow it to the loop.
                is Move.Unfinished -> ask(at, costs.abandon(now), wanted)
            }
        }

    /** The rebinds the active path's silence asks for, each through [hold]; one it gives up drops an unfinished move. */
    val rebinds: Rebinds =
        Rebinds(q, silence, hold, { move.moving(hold.held) }) {
            when (val now = move) {
                is Move.Unfinished -> move = Move.Settled(costs.abandon(now))
                is Move.Settled, is Move.Landing -> Unit
            }
        }

    /** What quiche is told of a datagram on socket [on] at [now]: [Move.readOn], then [MoveCosts.leftOr]. */
    fun recvFrom(
        on: SocketTicket,
        now: Nanos,
    ): RecvFrom {
        ears.arrived()
        if (move.readOn(on) == ReadOn.Second) return move.second().info
        if (move.carrying().socket != on) return costs.leftOr(on, move.carrying()).info
        state.heard()
        silence.answered(now)
        return move.carrying().info
    }

    fun window(full: Window): Window = move.window(full)

    fun sorting(): Sorting = move.sorting()

    /** Where a datagram quiche wrote from the local address at [from] goes: out of the socket that holds that address. */
    fun outgoing(from: Long): Outgoing = move.outgoing(q, from)

    /** Where the carrying socket sends, whichever address quiche wrote a datagram for. */
    fun fromSocket(): Outgoing.To = move.carrying().out

    /** The connection is established: the peer is given the spare ids a move needs. */
    fun established(): Issued = costs.established()

    /** What the last push-out of the client's own ids came to, once ([OwnIds.took]). */
    fun pushed(): Push = costs.pushed()

    /** The socket is wanted where [wanted] says, the handshake's [gate] as it stands ([MoveHold.want]). */
    fun want(
        now: Nanos,
        wanted: MoveWanted,
        gate: MoveGate,
    ): Want = hold.want(now, wanted, gate, move.settledOn(wanted))

    /**
     * The loop's second socket [ticket] leaves from [local], assumed [prior]: its path is probed, or, the peer forbidding
     * migration, declined; none is asked before confirmation ([MoveHold.want]). A stale socket changes nothing.
     */
    fun move(
        now: Nanos,
        local: PathKey,
        prior: RttPrior,
        ticket: SocketTicket,
    ): MoveAnswer {
        val asked =
            when (val awaited = move.awaiting(ticket)) {
                is Awaited.Ask -> awaited.asked
                is Awaited.Stale -> return MoveAnswer.Stale
            }
        when (q.api.connPeerMigrationPermission(q.handle)) {
            is PeerMigrationPermission.Permitted -> Unit
            is PeerMigrationPermission.Forbidden, is PeerMigrationPermission.NotYetNegotiated -> return decline(asked)
        }
        costs.topUp(PushTurn.Allowed)
        val hearing = ears.judge(now)
        val at = peer.endpointAt(local, prior, ticket, factory)
        val from = asked.from
        state.validating()
        return when (val probed = peer.probe(at)) {
            is ProbeOutcome.Probed ->
                when (asked.toward.old.deadAt(ears.arrivals())) {
                    // The old path is dark: nothing waits for the new one's validation; quiche carries on it from this pass (RFC 9000 §9.2).
                    true -> switchAtOnce(now, from, at, asked.toward)
                    false -> {
                        move = Move.Probing(from, at, 0, q.cadenceFrom(now), asked.toward)
                        MoveAnswer.Following
                    }
                }
            is ProbeOutcome.Rejected -> {
                move = Move.Stranded(from, at, Unprobed.NoSpareId, q.retryAt(now, 0), asked.toward)
                if (probed.endsMove(hearing) && asked.toward.need == Need.Required) MoveAnswer.NoUsablePath else MoveAnswer.Following
            }
        }
    }

    /**
     * Each serve with the connection in [life]: a move held goes once [gate] opens or a spare id came ([holdTurn]), a
     * move's path is validated ([MoveValidation]) and the ids the peer retired are replaced, until the close point, after
     * which nothing is asked, probed or migrated.
     */
    fun step(
        now: Nanos,
        life: Life,
        gate: MoveGate,
    ): PathStep {
        if (holdTurn(life) == HoldTurn.Runs && hold.step(now, gate) == PathStep.NoUsablePath) return PathStep.NoUsablePath
        return when (life) {
            is Life.Running -> validation.step(now).also { costs.replaceRetired(ears.arrivals()) }
            is Life.Closing, is Life.Over -> PathStep.Steady
        }
    }

    /**
     * Offers the time the next challenge, abandonment or probe of a move falls due; offers nothing when settled, nor once
     * the connection is closing.
     */
    fun offerWake(
        sink: WakeSink,
        life: Life,
    ) {
        if (holdTurn(life) == HoldTurn.Runs) hold.offerWake(sink)
        when (life) {
            is Life.Running -> move.offerWake(sink)
            is Life.Closing, is Life.Over -> Unit
        }
    }

    /**
     * Whether a move held waiting may go, or wake the connection, now: not while a landing stands, whose end the move
     * waits for, nor once the connection is closing, when it asks for no socket.
     */
    private fun holdTurn(life: Life): HoldTurn =
        when (move) {
            is Move.Landing -> HoldTurn.Rests
            is Move.Settled, is Move.Unfinished ->
                when (life) {
                    is Life.Running -> HoldTurn.Runs
                    is Life.Closing, is Life.Over -> HoldTurn.Rests
                }
        }

    /** The OS reports another usable network under the socket: the move is followed afresh ([Move.onNewNetwork]). */
    fun networkChanged(now: Nanos) = run { move = move.onNewNetwork(now) }

    /** The loop refused the socket [ticket] names: the move that asked for it ends, and the connection stays where it is. */
    fun refused(ticket: SocketTicket): SecondHeld =
        when (val awaited = move.awaiting(ticket)) {
            is Awaited.Ask ->
                when (awaited.asked.toward.asked) {
                    WantCause.Route -> SecondHeld.Lost
                    WantCause.Reopen -> SecondHeld.LostReopen
                }.also { move = Move.Settled(awaited.asked.from) }
            is Awaited.Stale -> SecondHeld.Stale
        }

    /**
     * The loop lost the second socket [ticket] names, the connection in [life]: the move it served ends where it
     * started, and a landing on it migrates back to the socket the loop still carries on; once the connection is
     * closing the landing only ends, its close going out of that socket.
     */
    fun lost(
        now: Nanos,
        ticket: SocketTicket,
        life: Life,
    ): SecondLoss =
        when (val holding = move.holding(ticket)) {
            is Holding.Stale -> SecondLoss.Stale
            is Holding.Unfinished -> SecondLoss.MoveEnded.also { move = Move.Settled(costs.abandon(holding.move)) }
            is Holding.Landing ->
                when (life) {
                    is Life.Running ->
                        when (val back = landings.back(now, holding.landing)) {
                            is Back.Home -> SecondLoss.MovedBack.also { move = back.settled }
                            is Back.Refused -> SecondLoss.NoPathBack
                        }
                    is Life.Closing, is Life.Over -> SecondLoss.MoveEnded.also { move = landings.dropped(holding.landing) }
                }
        }

    /** The loop promoted the socket [ticket] names: a landing on it is settled there ([MoveLandings.promoted]). */
    fun promoted(ticket: SocketTicket): Promoted =
        when (val holding = move.holding(ticket)) {
            is Holding.Landing -> Promoted.Settled.also { move = landings.promoted(holding.landing) }
            is Holding.Unfinished, is Holding.Stale -> Promoted.Stale
        }

    /**
     * The old path [from] is dark, so quiche migrates to [at] now, its path still being validated (the probe asked for
     * that): its data leaves from the new socket in this pass. Where quiche will not migrate, the path is probed as usual.
     */
    private fun switchAtOnce(
        now: Nanos,
        from: LocalAddr,
        at: LocalAddr,
        toward: MoveWanted,
    ): MoveAnswer =
        when (peer.migrate(at)) {
            is MigrateOutcome.Migrated -> {
                // What the dark path had in flight is resent on the new one in this pass, not at the next timer (the same as a landing's).
                peer.requeue(from)
                silence.newPath(now)
                move = Move.Landing(from, at, toward, Promotion.Validating(0, q.cadenceFrom(now)))
                MoveAnswer.FollowingAtOnce
            }
            is MigrateOutcome.Rejected -> {
                move = Move.Probing(from, at, 0, q.cadenceFrom(now), toward)
                MoveAnswer.Following
            }
        }

    /** What the carrying path is known to be at a report: dark when the network was reported down, or the path read silent, and nothing came back since. */
    fun oldPath(network: Carrying): OldPath =
        when (network) {
            Carrying.Dark -> OldPath.Dark(ears.arrivals())
            Carrying.Alive ->
                when (silence.now()) {
                    is PathNews.Silent -> OldPath.Dark(ears.arrivals())
                    is PathNews.Answering -> OldPath.Answering
                }
        }

    /** The connection cannot follow the socket [asked] awaited: the loop closes it, and the move is refused. */
    private fun decline(asked: Move.Asked): MoveAnswer {
        move = Move.Settled(asked.from)
        costs.close(asked.ticket)
        return MoveAnswer.Refused
    }

    /** Whether the path quiche carries on leaves from a validated endpoint ([Move.address]). */
    fun address(): PeerAddress = move.address()

    /** How an idle timeout reads while the move stands ([Move.idleEnd]). */
    fun idleEnd(idle: ConnEnd.IdleTimeout): ConnEnd = move.idleEnd(hold.held, idle)

    /** Hands [each] every endpoint this connection made, for its release, and frees the paths' own memory. */
    fun made(each: (LocalAddr) -> Unit) {
        costs.release(each)
        move.locals(each)
        events.free()
    }

    /** Whether a move open now already goes where [wanted] says ([Move.serves]). */
    fun serves(wanted: MoveWanted): Served = move.serves(hold.held, wanted)

    /** As [serves], but the socket the connection carries on never counts: [wanted] is the same address on a port of its own ([Move.reopens]). */
    fun reopens(wanted: MoveWanted): Served = move.reopens(hold.held, wanted)

    /**
     * The standby link was let go: a move toward it that is still unfinished is given up, its second socket closed, and
     * no rung toward it is owed. A move already landing, or one that carries, is not undone: it carries until a move
     * back.
     */
    fun unpinned() {
        rebinds.unpinned()
        hold.unpinned()
        when (val now = move) {
            is Move.Unfinished ->
                when (now.heading().pin) {
                    is SocketPin.Network -> move = Move.Settled(costs.abandon(now))
                    is SocketPin.Default -> Unit
                }
            is Move.Settled, is Move.Landing -> Unit
        }
    }

    /**
     * Asks the loop at [now] for the socket a move where [wanted] says leaves from, the connection carrying on [from]
     * until then; an ask the loop has not answered by a validation's abandonment bound is given up ([openAbandonAt]).
     */
    private fun ask(
        now: Nanos,
        from: LocalAddr,
        wanted: MoveWanted,
    ): Opening {
        val ticket = costs.nextTicket()
        move = Move.Asked(from, ticket, wanted, q.openAbandonAt(now)).also { rebinds.opening() }
        costs.open(ticket, wanted)
        return Opening.Asked
    }
}
