@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: every Paths variant lives in one.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.MigrateOutcome
import com.ditchoom.quic.quiche.PeerMigrationPermission
import com.ditchoom.quic.quiche.ProbeOutcome
import com.ditchoom.quic.quiche.QuicheRecvInfo
import com.ditchoom.quic.quiche.anyOfItsFamily
import com.ditchoom.quic.quiche.connPeerMigrationPermission
import com.ditchoom.quic.quiche.core.life.Life
import com.ditchoom.quic.quiche.core.life.PeerAddress
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.time.WakeSink
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.sansio.SystemEntropy

/** Whether the socket a client's path leaves from is open, as its loop last said. */
internal sealed interface CarryingSocket {
    data object Open : CarryingSocket

    /** It failed for good, as [fault] says: the connection has no path until another socket carries. */
    class Gone(
        val fault: SocketFault,
    ) : CarryingSocket
}

/** Whether a datagram that came on the path under test is with quiche, which has not said yet whether it is the peer's. */
private enum class Tested { Quiet, Fed }

/** What a client does without its carrying socket. */
internal enum class SocketLoss {
    /** It asks for another and lives on, bounded by its idle timeout. */
    Replacing,

    /** A second socket was being probed already: quiche carries on it from now on, its path still being validated. */
    CarriedOn,

    /** No other socket can ever carry it. */
    Final,
}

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
    private var socket: CarryingSocket = CarryingSocket.Open
    private var tested = Tested.Quiet
    private val events = PathEvents(q, factory)
    private val peer = TowardPeer(q, opened)
    private val ears = PeerHearing(q)
    private val costs = MoveCosts(q, peer, ids, random, factory, free, ask)
    private val landings = MoveLandings(peer, costs, silence)
    private val validation = MoveValidation(q, state, events, peer, ears, costs, silence, { socket }, { rebinds.another() })

    /**
     * Where the socket is wanted, and whether it waits to move there; a new move gives up an unfinished one first, and
     * names its socket with the next ticket. From the ask on the move is open ([Move.Asked]). A landing is never given
     * up: the move waits until the loop promoted or lost its socket.
     */
    val hold =
        MoveHold(q, ears, { socket }) { at, wanted ->
            when (val now = move) {
                is Move.Landing -> overtake(at, now, wanted)
                is Move.Settled -> ask(at, now.on, wanted.leaving(socket))
                // Before the new socket's open is asked, so no promotion of the old probe can follow it to the loop.
                is Move.Unfinished -> ask(at, costs.abandon(now), wanted.leaving(socket))
            }
        }

    /** The rebinds the active path's silence asks for, each through [hold]; one it gives up drops an unfinished move. */
    val rebinds: Rebinds =
        Rebinds(q, silence, hold, { moving() }) {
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
        if (move.readOn(on) ==
            ReadOn.Second
        ) {
            return move.second().info.also { if (move is Move.Probing || move is Move.Stranded) tested = Tested.Fed }
        }
        if (move.carrying().socket != on) return costs.leftOr(on, move.carrying()).info
        state.heard()
        silence.answered(now)
        if (move is Move.Landing) tested = Tested.Fed
        return move.carrying().info
    }

    /**
     * Quiche read the datagram [recvFrom] was asked for: a packet of the peer's on the path under test shows that it carries, and it is
     * asked at the first pace again. Quiche's count is asked, as anybody can send a datagram there.
     */
    fun fed() {
        if (tested == Tested.Quiet) return
        tested = Tested.Quiet
        move =
            move.paced {
                when (it.hopes()) {
                    Hopes.High -> it
                    Hopes.Lower -> it.heard(q.questions())
                }
            }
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
    ): Want =
        hold.want(
            now,
            wanted,
            gate,
            when (wanted.asked) {
                WantCause.Route -> move.settledOn(wanted)
                // The same address on another network: the socket there is what it asks to leave.
                WantCause.Reopen -> Served.Not
            },
        )

    /**
     * The route is where the socket [ticket] names is, as [home] says: a move held or unfinished toward anywhere else is given up, and a rung
     * owed there is owed here. A landing, or a socket that is not [ticket]'s any more, is left as it is: the edge judges what it lands on.
     */
    fun stays(
        now: Nanos,
        ticket: SocketTicket,
        home: MoveWanted,
    ): CameBack {
        var came = hold.stays(home)
        when (val open = move) {
            is Move.Unfinished ->
                if (open.carrying().socket == ticket && open.heading().elsewhere(home) == Elsewhere.Yes) {
                    move = Move.Settled(costs.abandon(open))
                    came = CameBack.GaveUp
                }
            is Move.Settled, is Move.Landing -> Unit
        }
        rebinds.stays(now, home)
        return came
    }

    /**
     * The loop's second socket [ticket] leaves from [local], assumed [prior]: its path is probed, or, the peer forbidding
     * migration, declined; none is asked before confirmation ([MoveHold.want]). A stale socket changes nothing.
     */
    fun move(
        now: Nanos,
        local: PeerKey,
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
                when (socket is CarryingSocket.Gone || asked.toward.old.deadAt(ears.arrivals())) {
                    // The old path is dark: nothing waits for the new one's validation; quiche carries on it from this pass (RFC 9000 §9.2).
                    true -> switchAtOnce(now, from, at, asked.toward)
                    false -> {
                        move = Move.Probing(from, at, 0, validation.cadenceToward(now, asked.toward, Pace.begins(now)), asked.toward)
                        MoveAnswer.Following
                    }
                }
            is ProbeOutcome.Rejected -> {
                move = Move.Stranded(from, at, Unprobed.NoSpareId, q.retryAt(now, 0, Pace.begins(now)), asked.toward)
                val final = probed.endsMove(hearing) && asked.toward.need == Need.Required && socket is CarryingSocket.Open
                if (final) MoveAnswer.NoUsablePath else MoveAnswer.Following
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
            is Life.Running -> {
                val awaited = move is Move.Asked
                val step = validation.step(now)
                // An ask the loop never answered is given up: that is its answer.
                if (awaited && move !is Move.Asked) rebinds.answered(now)
                costs.replaceRetired(ears.arrivals())
                step
            }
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

    /**
     * The OS said something at [now] that names no other network for the socket: the path under test is asked at once, at the first pace again.
     * The validations that failed still count, as nothing says that they were of another network. Without a socket the next one is asked for
     * sooner ([Rebinds.spoke]).
     */
    fun networkSpoke(now: Nanos) {
        move = move.paced { it.reported(now) }
        when (socket) {
            is CarryingSocket.Open -> Unit
            is CarryingSocket.Gone -> rebinds.spoke(now)
        }
    }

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

    /**
     * The carrying socket failed for good at [now], as [fault] says: another one is asked at once, wherever the default route leaves from,
     * and again on the rebind ladder and at each network news. Where none can ever be had (the handshake is unconfirmed, or
     * the peer allows no move) the connection cannot live on.
     */
    fun socketGone(
        now: Nanos,
        fault: SocketFault,
        gate: MoveGate,
    ): SocketLoss {
        socket = CarryingSocket.Gone(fault)
        silence.socketGone()
        if (gate == MoveGate.Shut) return SocketLoss.Final
        rebinds.keepLastId(now)
        val carriedOn = carryOnSecond(now, rebinds.another())
        return when (rebinds.socketGone(now, anywhere(), gate)) {
            Rebound.Forbidden -> SocketLoss.Final
            Rebound.Asked, Rebound.Served, Rebound.Deferred, Rebound.Held, Rebound.Stale, Rebound.Rested, Rebound.GaveUp -> carriedOn
        }
    }

    /**
     * The carrying socket failed for good at [now], as [fault] says, past the close point: no other is asked for, and what is still to be sent goes
     * out on the second one, if one is being probed or made.
     */
    fun socketGoneClosing(
        now: Nanos,
        fault: SocketFault,
    ): SocketLoss {
        socket = CarryingSocket.Gone(fault)
        silence.socketGone()
        return carryOnSecond(now, Another.NoId)
    }

    /**
     * Without a carrying socket the second one carries at once, its path still being validated: nothing else could. One that waited for its
     * next try is judged anew, as it would be had it failed now: given up where [another] can be asked for in its place, else tried at [now].
     */
    private fun carryOnSecond(
        now: Nanos,
        another: Another,
    ): SocketLoss {
        val probing =
            when (val open = move) {
                is Move.Probing ->
                    when (open.toward.need) {
                        Need.Required, Need.Optional -> open
                        // Its cadence ends when an answer would be late, which no longer matters.
                        Need.Prompt ->
                            Move.Probing(
                                open.from,
                                open.to,
                                open.failed,
                                validation.cadenceToward(now, open.toward, open.cadence.pace),
                                open.toward,
                            )
                    }
                is Move.Stranded -> {
                    if (another == Another.Possible) {
                        move = Move.Settled(costs.abandon(open))
                        return SocketLoss.Replacing
                    }
                    when (peer.probe(open.at)) {
                        is ProbeOutcome.Probed -> {
                            val failed = open.retry.failed
                            Move.Probing(open.from, open.at, failed, q.cadenceFrom(now, open.retry.pace), open.toward)
                        }
                        is ProbeOutcome.Rejected -> {
                            move = open.again(Retry(now, open.retry.failed, open.retry.pace, now))
                            return SocketLoss.Replacing
                        }
                    }
                }
                is Move.Settled, is Move.Asked, is Move.Landing -> return SocketLoss.Replacing
            }
        move = probing
        return when (peer.migrate(probing.to)) {
            is MigrateOutcome.Migrated -> {
                peer.requeue(probing.from)
                val validating = Promotion.Validating(probing.failed, probing.cadence.at(probing.cadence.pace.counting(q.questions())))
                move = Move.Landing(probing.from, probing.to, probing.toward, validating)
                SocketLoss.CarriedOn
            }
            is MigrateOutcome.Rejected -> SocketLoss.Replacing
        }
    }

    /** Wherever the default route leaves from, in the family of the socket the connection carries on. */
    private fun anywhere(): MoveWanted = MoveWanted(move.carrying().key.anyOfItsFamily(), RttPrior.CONFIGURED)

    /** Whether a move is open ([Move.moving]); without a carrying socket one that quiche follows unvalidated can still be given up. */
    private fun moving(): Moving =
        when (val now = move) {
            is Move.Landing -> if (now.promotion is Promotion.Validating && socket is CarryingSocket.Gone) Moving.Open else Moving.Landing
            is Move.Settled, is Move.Unfinished -> now.moving(hold.held)
        }

    /**
     * A socket is wanted at [now] where [wanted] says while [landing] stands: it waits for the landing's end, except where no socket carries
     * and the landing's path has not answered. That is an attempt like any other, and is given up for the new one.
     */
    private fun overtake(
        now: Nanos,
        landing: Move.Landing,
        wanted: MoveWanted,
    ): Opening {
        if (landing.promotion is Promotion.Asked || socket is CarryingSocket.Open) return Opening.AfterLanding
        return when (peer.migrate(landing.from)) {
            is MigrateOutcome.Migrated -> {
                peer.requeue(landing.to)
                val left =
                    Move.Stranded(
                        landing.from,
                        landing.to,
                        Unprobed.ValidationFailed,
                        Retry(now, 0, Pace.begins(now), now),
                        landing.toward,
                    )
                ask(now, costs.abandon(left), wanted.leaving(socket))
            }
            is MigrateOutcome.Rejected -> Opening.AfterLanding
        }
    }

    /** Whether the socket quiche's path leaves from is still open. */
    fun carryingSocket(): CarryingSocket = socket

    /** Network news at [now]: a rung owed starts again at its first wait, or at once while no socket carries. */
    fun renewed(
        now: Nanos,
        bind: Rebind,
    ) = when (socket) {
        is CarryingSocket.Open -> rebinds.renewed(now, bind)
        is CarryingSocket.Gone -> rebinds.renewed(now, bind, first = Span(0L))
    }

    /** The loop promoted the socket [ticket] names at [now]: a landing on it is settled there ([MoveLandings.promoted]). */
    fun promoted(
        now: Nanos,
        ticket: SocketTicket,
    ): Promoted =
        when (val holding = move.holding(ticket)) {
            is Holding.Landing ->
                Promoted.Settled.also {
                    move = landings.promoted(holding.landing)
                    socket = CarryingSocket.Open
                    silence.carried(now)
                    rebinds.carried()
                    hold.landed(holding.landing)
                }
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
                move = Move.Landing(from, at, toward, Promotion.Validating(0, q.cadenceFrom(now, Pace.begins(now))))
                MoveAnswer.FollowingAtOnce
            }
            is MigrateOutcome.Rejected -> {
                move = Move.Probing(from, at, 0, q.cadenceFrom(now, Pace.begins(now)), toward)
                MoveAnswer.Following
            }
        }

    /** This want, made as the socket the connection carries on is [socket]: a path without a socket is dark, so the new one carries at once. */
    private fun MoveWanted.leaving(socket: CarryingSocket): MoveWanted =
        when (socket) {
            is CarryingSocket.Open -> this
            is CarryingSocket.Gone -> seenAs(OldPath.Dark(ears.arrivals()))
        }

    /** What the carrying path is known to be at a report: dark when the network was reported down, or the path read silent, and nothing came back since. */
    fun oldPath(network: Carrying): OldPath =
        when (network) {
            Carrying.Dark -> OldPath.Dark(ears.arrivals())
            Carrying.Alive ->
                when (silence.now()) {
                    is PathNews.Silent -> OldPath.Dark(ears.arrivals())
                    is PathNews.Answering, is PathNews.Unheard, is PathNews.Late -> OldPath.Answering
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
     * back. With no socket at all, the rung owed is asked of the default route at [now].
     */
    fun unpinned(now: Nanos) {
        when (socket) {
            is CarryingSocket.Open -> rebinds.unpinned()
            is CarryingSocket.Gone -> rebinds.unpinned(now, anywhere())
        }
        hold.unpinned()
        when (val open = move) {
            is Move.Unfinished ->
                when (open.heading().pin) {
                    is SocketPin.Network -> move = Move.Settled(costs.abandon(open))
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
