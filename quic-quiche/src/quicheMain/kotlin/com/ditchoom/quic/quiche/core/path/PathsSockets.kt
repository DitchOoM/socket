@file:Suppress("ktlint:standard:filename") // rule Q names the file path/Paths*: the loop's answers are followed here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.PeerMigrationPermission
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.udp.MoveRefusal
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/**
 * What follows from what the loop says of a client's sockets: one opened, was refused, carries, or was lost. Part of [ClientMachine], and
 * inside the connection only.
 */
@Confined
internal class SocketAnswers(
    private val facts: PathFacts,
    private val state: PathState,
    private val acts: PathActs,
    private val ears: PeerHearing,
    private val silence: PathSilence,
    private val network: NetworkWatch,
    private val hold: MoveHold,
    private val rebinds: Rebinds,
    private val validation: MoveValidation,
) {
    /** The loop's second socket is followed, or declined; one of an ask that is awaited no more changes nothing. */
    fun opened(
        now: Nanos,
        event: PathEvent.Opened,
        home: PathHome,
    ): PathOutcome {
        val answer = follow(now, event)
        val seen =
            when (answer) {
                MoveAnswer.Following, MoveAnswer.FollowingAtOnce, MoveAnswer.NoUsablePath -> {
                    network.moved()
                    if (answer == MoveAnswer.NoUsablePath) PathMark.Refused else PathMark.Moved
                }
                // The peer did not take the move: the socket stays, and is probed at once, as the report that asked for the move is a hint.
                MoveAnswer.Refused -> PathMark.Refused.also { home.probes(now) }
                MoveAnswer.Stale -> {
                    rebinds.answered(now)
                    return PathOutcome.GoesOn
                }
            }
        home.run(now, PathCommand.Write)
        home.marks(now, seen)
        // The migration is made already: the flight and the observer say so now, and quiche writes on the new path this pass.
        if (answer == MoveAnswer.FollowingAtOnce) home.migrated(now)
        home.run(now, PathCommand.MarkPush)
        rebinds.answered(now)
        return if (answer == MoveAnswer.NoUsablePath) PathOutcome.Ends(ConnEnd.NoUsablePath) else PathOutcome.GoesOn
    }

    private fun follow(
        now: Nanos,
        opened: PathEvent.Opened,
    ): MoveAnswer {
        val asked =
            when (val awaited = state.move.awaiting(opened.ticket)) {
                is Awaited.Ask -> awaited.asked
                is Awaited.Stale -> return MoveAnswer.Stale
            }
        when (facts.permission()) {
            is PeerMigrationPermission.Permitted -> Unit
            is PeerMigrationPermission.Forbidden, is PeerMigrationPermission.NotYetNegotiated -> {
                state.stands(Move.Settled(asked.from))
                acts.close(asked.ticket)
                return MoveAnswer.Refused
            }
        }
        acts.supplyIds(PathCommand.SupplyIds.AndPushOut)
        val hearing = ears.judge(now)
        val at = acts.take(opened)
        val from = asked.from
        state.validating()
        return when (val answer = acts.ask(at, asked.toward)) {
            is PathAnswer.Done ->
                if (state.socket is CarryingSocket.Gone || asked.toward.old.deadAt(ears.arrivals())) {
                    // The old path is dark: nothing waits for the new one's validation; it carries from this pass on (RFC 9000 §9.2).
                    switchAtOnce(now, from, at, asked.toward)
                } else {
                    state.stands(Move.Probing(from, at, 0, validation.cadenceToward(now, asked.toward, Pace.begins(now)), asked.toward))
                    MoveAnswer.Following
                }
            is PathAnswer.Refused -> {
                state.stands(Move.Stranded(from, at, Unprobed.NoSpareId, facts.retryAt(now, 0, Pace.begins(now)), asked.toward))
                val final = answer.endsMove(hearing) && asked.toward.need == Need.Required && state.socket is CarryingSocket.Open
                if (final) MoveAnswer.NoUsablePath else MoveAnswer.Following
            }
        }
    }

    /**
     * The old path [from] is dark, so [at]'s carries now, still being validated (the question asked for that): its data leaves from
     * the new socket in this pass. Where quiche will not migrate, the path is asked as usual.
     */
    private fun switchAtOnce(
        now: Nanos,
        from: PathEnd,
        at: PathEnd,
        toward: MoveWanted,
    ): MoveAnswer =
        when (acts.carry(at)) {
            is PathAnswer.Done -> {
                // What the dark path had in flight is resent on the new one in this pass, not at the next timer (the same as a landing's).
                acts.resend(from)
                silence.newPath(now)
                state.stands(Move.Landing(from, at, toward, Promotion.Validating(0, facts.cadence(now, Pace.begins(now)))))
                MoveAnswer.FollowingAtOnce
            }
            is PathAnswer.Refused -> {
                state.stands(Move.Probing(from, at, 0, facts.cadence(now, Pace.begins(now)), toward))
                MoveAnswer.Following
            }
        }

    /**
     * The move that asked for the socket ends, and the connection stays where it is; a rebind may ask again on its ladder. A refusal ends the
     * connection only where the carrying socket is gone and its io opens no other, now or ever.
     */
    fun notOpened(
        now: Nanos,
        event: PathEvent.NotOpened,
        home: PathHome,
    ): PathOutcome {
        val asked =
            when (val awaited = state.move.awaiting(event.ticket)) {
                is Awaited.Ask -> awaited.asked
                is Awaited.Stale -> return PathOutcome.GoesOn
            }
        state.stands(Move.Settled(asked.from))
        rebinds.refused(now)
        when (asked.toward.asked) {
            WantCause.Route -> home.marks(now, event.why.mark())
            // The report that asked for the socket was a hint: the old socket carries on and is probed at once.
            WantCause.Reopen -> {
                home.marks(now, PathMark.ReopenKept)
                home.probes(now)
                return PathOutcome.GoesOn
            }
        }
        return when (event.why) {
            is MoveRefusal.Unopened, is MoveRefusal.Unpinnable, is MoveRefusal.Pinned -> PathOutcome.GoesOn
            is MoveRefusal.SocketLent, is MoveRefusal.NoSecond ->
                when (val socket = state.socket) {
                    is CarryingSocket.Open -> PathOutcome.GoesOn
                    is CarryingSocket.Gone -> PathOutcome.Ends(ConnEnd.SocketFailed(socket.fault))
                }
        }
    }

    /**
     * A landing on the socket is settled there: what the old path had in flight is resent from the new one, the old path's id is retired, and
     * its end is kept for what still arrives there.
     */
    fun promoted(
        now: Nanos,
        ticket: SocketTicket,
        home: PathHome,
    ) {
        val landing =
            when (val holding = state.move.holding(ticket)) {
                is Holding.Landing -> holding.landing
                is Holding.Unfinished, is Holding.Stale -> return
            }
        when (state.several.landed(landing)) {
            // What is on its way there still arrives, and quiche resends what does not.
            Stays.Open -> Unit
            Stays.No -> {
                acts.resend(landing.from)
                acts.retire(landing.from)
                acts.leave(landing.from)
            }
        }
        acts.supplyIds(PathCommand.SupplyIds.AndPushOut)
        state.stands(Move.Settled(landing.to))
        state.carriedBy(CarryingSocket.Open)
        silence.carried(now)
        rebinds.carried()
        hold.landed(landing)
        home.probes(now)
        home.run(now, PathCommand.MarkPush)
    }

    /**
     * The move the socket served ends where it started. A landing on it goes back to the socket the loop still carries on, what the lost path had in
     * flight resent there; where quiche will not go back the connection ends, its address gone. Once the connection is closing the landing
     * only ends, its close going out of that socket.
     */
    fun besideLost(
        now: Nanos,
        ticket: SocketTicket,
        home: PathHome,
    ): PathOutcome {
        when (state.several.lost(ticket)) {
            Lost.TheSpare -> {
                home.marks(now, PathMark.SecondLost)
                return PathOutcome.GoesOn
            }
            Lost.OfAMove -> Unit
        }
        when (val holding = state.move.holding(ticket)) {
            is Holding.Stale -> return PathOutcome.GoesOn
            is Holding.Unfinished -> state.stands(Move.Settled(acts.abandon(holding.move)))
            is Holding.Landing -> {
                val landing = holding.landing
                when (home.stage) {
                    PathStage.Unconfirmed, PathStage.Confirmed -> {
                        when (acts.carry(landing.from)) {
                            is PathAnswer.Done -> Unit
                            is PathAnswer.Refused -> {
                                home.marks(now, PathMark.SecondLost)
                                return PathOutcome.Ends(ConnEnd.NoWayBack)
                            }
                        }
                        acts.resend(landing.to)
                        acts.retire(landing.to)
                        acts.leave(landing.to)
                        silence.newPath(now)
                        state.stands(Move.Settled(landing.from))
                        home.marks(now, PathMark.SecondLost)
                        home.probes(now)
                        return PathOutcome.GoesOn
                    }
                    PathStage.Closing -> {
                        acts.leave(landing.to)
                        state.stands(Move.Settled(landing.from))
                    }
                }
            }
        }
        home.marks(now, PathMark.SecondLost)
        return PathOutcome.GoesOn
    }

    /**
     * Another socket is asked at once, wherever the default route leaves from, and again on the rebind ladder and at each network news; only the
     * idle timeout bounds the wait. Where none can ever be had (the handshake is unconfirmed, or the peer allows no move) the connection
     * ends. Past the close point no other is asked for, and what is still to be sent goes out on the second one, if there is one.
     */
    fun gone(
        now: Nanos,
        event: PathEvent.SocketGone,
        home: PathHome,
    ): PathOutcome {
        state.carriedBy(CarryingSocket.Gone(event.fault))
        silence.socketGone(now)
        val stage = home.stage
        when (stage) {
            PathStage.Closing -> {
                if (carryOnSecond(now, Another.NoId) == SocketLoss.CarriedOn) home.migrated(now)
                return PathOutcome.GoesOn
            }
            PathStage.Unconfirmed -> return PathOutcome.Ends(ConnEnd.SocketFailed(event.fault))
            PathStage.Confirmed -> Unit
        }
        rebinds.keepLastId(now)
        val loss = carryOnSecond(now, rebinds.another())
        when (rebinds.socketGone(now, state.anywhere(), stage.gate())) {
            Rebound.Forbidden -> return PathOutcome.Ends(ConnEnd.SocketFailed(event.fault))
            Rebound.Asked, Rebound.Served, Rebound.Deferred, Rebound.Held, Rebound.Stale, Rebound.Rested, Rebound.GaveUp -> Unit
        }
        home.marks(now, PathMark.SocketLost)
        if (loss == SocketLoss.CarriedOn) home.migrated(now)
        return PathOutcome.GoesOn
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
            when (val open = state.move) {
                is Move.Probing ->
                    when (open.toward.need) {
                        Need.Required, Need.Optional, Need.Ahead -> open
                        // Its cadence ends when an answer would be late, which no longer matters.
                        Need.Prompt, Need.Better -> {
                            val cadence = validation.cadenceToward(now, open.toward, open.cadence.pace)
                            Move.Probing(open.from, open.to, open.failed, cadence, open.toward)
                        }
                    }
                is Move.Stranded -> {
                    if (another == Another.Possible) {
                        state.stands(Move.Settled(acts.abandon(open)))
                        return SocketLoss.Replacing
                    }
                    when (acts.ask(open.at, open.toward)) {
                        is PathAnswer.Done ->
                            Move.Probing(open.from, open.at, open.retry.failed, facts.cadence(now, open.retry.pace), open.toward)
                        is PathAnswer.Refused -> {
                            state.stands(open.again(Retry(now, open.retry.failed, open.retry.pace, now)))
                            return SocketLoss.Replacing
                        }
                    }
                }
                is Move.Settled, is Move.Asked ->
                    when (val spare = state.several.takeAny()) {
                        is Spare.None -> return SocketLoss.Replacing
                        is Spare.Kept -> {
                            val from = if (open is Move.Unfinished) acts.abandon(open) else open.carrying()
                            Move.Probing(from, spare.end, 0, facts.cadence(now, Pace.begins(now)), spare.toward)
                        }
                    }
                is Move.Landing -> return SocketLoss.Replacing
            }
        state.stands(probing)
        return when (acts.carry(probing.to)) {
            is PathAnswer.Done -> {
                acts.resend(probing.from)
                val validating = Promotion.Validating(probing.failed, probing.cadence.at(probing.cadence.pace.counting(facts.questions())))
                state.stands(Move.Landing(probing.from, probing.to, probing.toward, validating))
                SocketLoss.CarriedOn
            }
            is PathAnswer.Refused -> SocketLoss.Replacing
        }
    }
}
