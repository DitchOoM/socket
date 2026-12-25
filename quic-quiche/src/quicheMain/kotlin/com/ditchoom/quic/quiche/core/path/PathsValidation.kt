@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: a move's path is validated here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.MigrateOutcome
import com.ditchoom.quic.quiche.ProbeOutcome
import com.ditchoom.quic.quiche.core.life.QuicheConnRef

/**
 * Where a client's move stands, and whether its carrying path answered since the move's last validation began: held
 * once, for the client's paths and the validation of their moves.
 */
@Confined
internal class MoveState(
    first: Move,
) {
    var move: Move = first
        private set
    var carryingHeard = Answered.Not
        private set

    /** The move stands at [next] from now on. */
    fun stands(next: Move) {
        move = next
    }

    /** The carrying path answered. */
    fun heard() {
        carryingHeard = Answered.Yes
    }

    /** A validation begins: the carrying path has not answered through it yet. */
    fun validating() {
        carryingHeard = Answered.Not
    }
}

/**
 * The validation of a client's move, read from quiche's path events each serve: an ask the loop never answers given up
 * at its bound; a fresh PATH_CHALLENGE each time its [Cadence] falls due, abandoned at its end; a move that found no path is probed again when its [Retry] falls due; once
 * the path validates quiche migrates to it, and the loop is asked to promote its socket ([Move.Landing]). Inside the
 * connection only.
 *
 * Two known limits, both where one frame of the peer retires two ids that are in use and brings one, while the path in use is not
 * validated yet: quiche gives that one id to the path in use (`0097-active-path-takes-the-id-first.patch`) and lets no other
 * path share it.
 *  - A server's way back, the validated path it would return to, has no id until the peer sends another; the client's next
 *    packet that is no probe says where it is and ends the wait.
 *  - A client's required move finds no id: quiche answers OutOfIdentifiers, and the move is tried again here ([Retry]).
 */
@Confined
internal class MoveValidation(
    private val q: QuicheConnRef,
    private val state: MoveState,
    private val events: PathEvents,
    private val peer: TowardPeer,
    private val ears: PeerHearing,
    private val costs: MoveCosts,
    private val silence: PathSilence,
    /** Whether the socket quiche's path leaves from is open, and, while it is not, whether another attempt can take a failed one's place. */
    private val socket: () -> CarryingSocket,
    private val another: () -> Another,
) {
    private enum class Attempt { Stands, GivenUp }

    private enum class Hurry { No, Yes }

    /**
     * Whether a move whose path failed validation [failed] times is given up. With a carrying socket, once that path answered through the
     * last of [ABANDON_AFTER_FAILURES]; without one at the first failure, if an id is left to make another attempt with.
     */
    private fun after(failed: Int): Attempt =
        when (socket()) {
            is CarryingSocket.Open ->
                if (failed >= ABANDON_AFTER_FAILURES && state.carryingHeard == Answered.Yes) Attempt.GivenUp else Attempt.Stands
            is CarryingSocket.Gone ->
                if (failed == 0) {
                    Attempt.Stands
                } else {
                    when (another()) {
                        Another.Possible -> Attempt.GivenUp
                        Another.NoId -> Attempt.Stands
                    }
                }
        }

    /** When a path whose validation failed [failed] times is probed again. */
    private fun retryAt(
        now: Nanos,
        failed: Int,
    ): Retry = retryAt(now, failed) { validationRetryAt(now, failed) }

    /**
     * When an endpoint whose [failed]th try found no path is tried again: as [carried] says while a socket carries, and without one ever more
     * rarely, however the try failed, since nothing but the idle timeout, if there is one, ends it.
     */
    private inline fun retryAt(
        now: Nanos,
        failed: Int,
        carried: () -> Retry,
    ): Retry =
        when (socket()) {
            is CarryingSocket.Open -> carried()
            is CarryingSocket.Gone -> validationRetryAt(now, failed, STANDING_DOUBLINGS)
        }

    fun step(now: Nanos): PathStep =
        when (val moving = state.move) {
            is Move.Probing -> follow(now, moving)
            is Move.Stranded -> reprobe(now, moving)
            is Move.Asked -> unanswered(now, moving)
            is Move.Landing ->
                when (val promotion = moving.promotion) {
                    is Promotion.Validating -> settle(now, moving, promotion)
                    is Promotion.Asked -> PathStep.Steady
                }
            is Move.Settled -> PathStep.Steady
        }

    /**
     * A move made before its path was validated (the old path was dark): once the path validates the loop is asked to
     * promote its socket; one that fails, or is not answered by its cadence's end, takes quiche back to the old path, which
     * keeps its socket, and the new endpoint is probed again later. Nothing here ends the connection.
     */
    private fun settle(
        now: Nanos,
        landing: Move.Landing,
        validating: Promotion.Validating,
    ): PathStep =
        when (events.verdict(landing.to.key)) {
            PathVerdict.Validated -> {
                costs.promote(landing.to.socket)
                state.stands(Move.Landing(landing.from, landing.to, landing.toward, Promotion.Asked))
                PathStep.Steady
            }
            PathVerdict.Failed -> fallBack(now, landing, validating)
            PathVerdict.Undecided -> {
                when {
                    now.value >= validating.cadence.abandonAt.value -> fallBack(now, landing, validating)
                    now.value < validating.cadence.challengeDue.value -> PathStep.Steady
                    else ->
                        when (peer.probe(landing.to)) {
                            is ProbeOutcome.Probed -> {
                                state.stands(
                                    Move.Landing(
                                        landing.from,
                                        landing.to,
                                        landing.toward,
                                        Promotion.Validating(validating.failed, validating.cadence.challenged(now)),
                                    ),
                                )
                                PathStep.Challenged
                            }
                            is ProbeOutcome.Rejected -> fallBack(now, landing, validating)
                        }
                }
            }
            PathVerdict.Unreadable -> PathStep.Steady
        }

    /**
     * The new path did not validate: quiche goes back to the old path (what the new one had in flight is resent there),
     * and the endpoint is probed again later; the [ABANDON_AFTER_FAILURES]th time with the old path answering it is given up.
     * Where quiche will not go back, the move stays and is challenged anew.
     */
    private fun fallBack(
        now: Nanos,
        landing: Move.Landing,
        validating: Promotion.Validating,
    ): PathStep =
        when (peer.migrate(landing.from)) {
            is MigrateOutcome.Migrated -> {
                peer.requeue(landing.to)
                silence.newPath(now)
                val retry = retryAt(now, validating.failed + 1)
                val stranded = Move.Stranded(landing.from, landing.to, Unprobed.ValidationFailed, retry, landing.toward)
                if (after(retry.failed) == Attempt.GivenUp) {
                    state.stands(Move.Settled(costs.abandon(stranded)))
                    PathStep.Abandoned
                } else {
                    state.stands(stranded)
                    PathStep.ProbeFailed
                }
            }
            is MigrateOutcome.Rejected -> {
                state.stands(
                    Move.Landing(landing.from, landing.to, landing.toward, Promotion.Validating(validating.failed, q.cadenceFrom(now))),
                )
                PathStep.Steady
            }
        }

    /** An ask the loop has not answered by its [Move.Asked.abandonAt] is given up, its socket closed ([MoveCosts.abandon]). */
    private fun unanswered(
        now: Nanos,
        asked: Move.Asked,
    ): PathStep {
        if (now.value < asked.abandonAt.value) return PathStep.Steady
        state.stands(Move.Settled(costs.abandon(asked)))
        return PathStep.Abandoned
    }

    /**
     * A stranded endpoint is tried again once its [Retry] falls due: one that never had an id is probed with a fresh one,
     * one that failed validation on the id it kept, one that validated but could not be migrated to is migrated to; a
     * response after its validation was abandoned still validates the path, migrated to at once.
     */
    private fun reprobe(
        now: Nanos,
        stranded: Move.Stranded,
    ): PathStep {
        if (stranded.why == Unprobed.ValidationFailed && events.verdict(stranded.at.key) == PathVerdict.Validated) {
            return migrate(now, stranded.from, stranded.at, stranded.retry.failed, stranded.toward)
        }
        if (now.value < stranded.retry.due.value) return PathStep.Steady
        if (after(stranded.retry.failed) == Attempt.GivenUp) {
            state.stands(Move.Settled(costs.abandon(stranded)))
            return PathStep.Abandoned
        }
        costs.topUp(PushTurn.Held)
        val hearing = ears.judge(now)
        return when (stranded.why) {
            Unprobed.MigrationRefused -> migrate(now, stranded.from, stranded.at, stranded.retry.failed, stranded.toward)
            Unprobed.NoSpareId, Unprobed.ValidationFailed -> {
                when (val probed = peer.probe(stranded.at)) {
                    is ProbeOutcome.Probed -> {
                        state.validating()
                        state.stands(
                            Move.Probing(
                                stranded.from,
                                stranded.at,
                                stranded.retry.failed,
                                cadenceToward(now, stranded.toward),
                                stranded.toward,
                            ),
                        )
                    }
                    is ProbeOutcome.Rejected -> {
                        val final = probed.endsMove(hearing) && stranded.toward.need == Need.Required && socket() is CarryingSocket.Open
                        if (stranded.why == Unprobed.NoSpareId && final) {
                            return PathStep.NoUsablePath
                        }
                        val failed = stranded.retry.failed + 1
                        state.stands(stranded.again(retryAt(now, failed) { q.retryAt(now, failed) }))
                    }
                }
                PathStep.Reprobed
            }
        }
    }

    /**
     * The timers of a validation starting at [now] of the path [toward] wants: a [Need.Prompt] one ends when an answer would be late,
     * unless no socket carries, when a slow path is better than none.
     */
    fun cadenceToward(
        now: Nanos,
        toward: MoveWanted,
    ): Cadence =
        when (hurry(toward)) {
            Hurry.No -> q.cadenceFrom(now)
            Hurry.Yes -> q.cadenceFrom(now).within(now, silence.lateAfter())
        }

    /** Whether the path [toward] wants is given up as soon as its answer is late. */
    private fun hurry(toward: MoveWanted): Hurry =
        when (toward.need) {
            Need.Required, Need.Optional -> Hurry.No
            Need.Prompt ->
                when (socket()) {
                    is CarryingSocket.Open -> Hurry.Yes
                    is CarryingSocket.Gone -> Hurry.No
                }
        }

    private fun follow(
        now: Nanos,
        probing: Move.Probing,
    ): PathStep =
        when (events.verdict(probing.to.key)) {
            PathVerdict.Validated ->
                migrate(now, probing.from, probing.to, probing.failed, probing.toward)
            PathVerdict.Failed -> giveUp(now, probing)
            PathVerdict.Undecided -> tend(now, probing)
            PathVerdict.Unreadable -> PathStep.Steady
        }

    /** A validation quiche has not decided: abandoned at its cadence's end, else challenged afresh when due (RFC 9000 §8.2.1). */
    private fun tend(
        now: Nanos,
        probing: Move.Probing,
    ): PathStep {
        if (now.value >= probing.cadence.abandonAt.value) return giveUp(now, probing)
        if (now.value < probing.cadence.challengeDue.value) return PathStep.Steady
        return when (peer.probe(probing.to)) {
            is ProbeOutcome.Probed -> {
                state.stands(Move.Probing(probing.from, probing.to, probing.failed, probing.cadence.challenged(now), probing.toward))
                PathStep.Challenged
            }
            is ProbeOutcome.Rejected -> giveUp(now, probing)
        }
    }

    /**
     * The validation of [probing]'s path ended unanswered: the endpoint keeps the path's id and is probed again later, or,
     * the [ABANDON_AFTER_FAILURES]th time with the carrying path answering through it, the move is given up ([MoveCosts.dropSecond]);
     * a [Need.Prompt] one at once while a socket carries, as its answer came too late.
     */
    private fun giveUp(
        now: Nanos,
        probing: Move.Probing,
    ): PathStep {
        if (hurry(probing.toward) == Hurry.Yes || after(probing.failed + 1) == Attempt.GivenUp) {
            state.stands(Move.Settled(costs.abandon(probing)))
            return PathStep.Abandoned
        }
        val retry = retryAt(now, probing.failed + 1)
        state.stands(Move.Stranded(probing.from, probing.to, Unprobed.ValidationFailed, retry, probing.toward))
        return PathStep.ProbeFailed
    }

    /** quiche migrates to [to]'s validated path, and the loop is asked to promote its socket; one it refuses is retried. */
    private fun migrate(
        now: Nanos,
        from: LocalAddr,
        to: LocalAddr,
        failed: Int,
        toward: MoveWanted,
    ): PathStep =
        when (peer.migrate(to)) {
            is MigrateOutcome.Migrated -> {
                costs.promote(to.socket)
                state.stands(Move.Landing(from, to, toward))
                silence.newPath(now)
                PathStep.Migrated
            }
            is MigrateOutcome.Rejected -> {
                peer.retire(to)
                val retry = retryAt(now, failed + 1) { q.retryAt(now, failed + 1) }
                state.stands(Move.Stranded(from, to, Unprobed.MigrationRefused, retry, toward))
                PathStep.Steady
            }
        }
}
