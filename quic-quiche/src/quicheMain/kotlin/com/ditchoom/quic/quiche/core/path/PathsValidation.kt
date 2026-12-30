@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: a move's path is validated here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Span
import com.ditchoom.quic.quiche.core.udp.LeftSocket
import com.ditchoom.transport.network.Spread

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
    private val facts: PathFacts,
    private val state: PathState,
    private val acts: PathActs,
    private val ears: PeerHearing,
    private val silence: PathSilence,
    private val spread: Spread,
    /** While no socket carries, whether another attempt can take a failed one's place. */
    private val another: () -> Another,
) {
    private enum class Attempt { Stands, GivenUp }

    private enum class Hurry { No, Yes }

    /**
     * Whether a move whose path is to be tried again as [retry] says is given up. With a carrying socket, once that path answered through the
     * last validation and the new one was shown to be dead ([Retry.shown]); without one at the first failure, if an id is left to make another attempt with.
     */
    private fun after(retry: Retry): Attempt =
        when (state.socket) {
            is CarryingSocket.Open ->
                if (retry.shown() == Shown.Dead && state.carryingHeard == Answered.Yes) Attempt.GivenUp else Attempt.Stands
            is CarryingSocket.Gone ->
                if (retry.failed == 0) {
                    Attempt.Stands
                } else {
                    when (another()) {
                        Another.Possible -> Attempt.GivenUp
                        Another.NoId -> Attempt.Stands
                    }
                }
        }

    /** When a path whose validation, timed by [cadence], failed as the [failed]th is probed again: the pace of its questions goes on. */
    private fun retryAt(
        now: Nanos,
        failed: Int,
        cadence: Cadence,
    ): Retry {
        val questions = facts.questions()
        val pace = if (cadence.pace.askedByQuiche(questions)) cadence.pace.asked(now, questions) else cadence.pace
        return when (state.socket) {
            is CarryingSocket.Open -> Retry(later(now, pace.next), failed, pace, now)
            is CarryingSocket.Gone -> Retry(spread.standingRetryAt(now, failed), failed, pace, now)
        }
    }

    /**
     * When an endpoint whose [failed]th try found no path is tried again: as [carried] says while a socket carries, and without one ever more
     * rarely, however the try failed, since nothing but the idle timeout, if there is one, ends it.
     */
    private inline fun retryAt(
        now: Nanos,
        failed: Int,
        pace: Pace,
        carried: () -> Retry,
    ): Retry =
        when (state.socket) {
            is CarryingSocket.Open -> carried()
            is CarryingSocket.Gone -> Retry(spread.standingRetryAt(now, failed), failed, pace, now)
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
     * Nobody was here to ask, to open a socket or to hear an answer until [now]: no try has failed for it. What was under way has its whole
     * time from here, and a path under test is asked at once, as its question is long due.
     */
    fun unattended(now: Nanos) {
        when (val moving = state.move) {
            is Move.Probing -> {
                val cadence = cadenceToward(now, moving.toward, moving.cadence.pace).at(moving.cadence.pace)
                state.stands(Move.Probing(moving.from, moving.to, moving.failed, cadence, moving.toward))
            }
            is Move.Landing ->
                when (val promotion = moving.promotion) {
                    is Promotion.Validating -> {
                        val cadence = facts.cadence(now, promotion.cadence.pace).at(promotion.cadence.pace)
                        state.stands(Move.Landing(moving.from, moving.to, moving.toward, Promotion.Validating(promotion.failed, cadence)))
                    }
                    is Promotion.Asked -> Unit
                }
            is Move.Asked -> state.stands(Move.Asked(moving.from, moving.ticket, moving.toward, facts.openAbandonAt(now)))
            is Move.Stranded, is Move.Settled -> Unit
        }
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
        when (facts.verdict(landing.to)) {
            PathVerdict.Validated -> {
                acts.promote(landing.to.socket)
                state.stands(Move.Landing(landing.from, landing.to, landing.toward, Promotion.Asked.Leaving))
                PathStep.Steady
            }
            PathVerdict.Failed -> fallBack(now, landing, validating)
            PathVerdict.Undecided -> {
                when {
                    now.value >= validating.cadence.abandonAt.value -> fallBack(now, landing, validating)
                    now.value < validating.cadence.challengeDue.value -> PathStep.Steady
                    else ->
                        askAgain(now, landing.to, landing.toward, validating.cadence, { fallBack(now, landing, validating) }) {
                            Move.Landing(landing.from, landing.to, landing.toward, Promotion.Validating(validating.failed, it))
                        }
                }
            }
            PathVerdict.Unreadable -> PathStep.Steady
        }

    /**
     * The new path did not validate: quiche goes back to the old path (what the new one had in flight is resent there),
     * and the endpoint is probed again later; once it is shown to be dead ([Retry.shown]) and the old path answers it is given up.
     * Where quiche will not go back, the move stays and is challenged anew.
     */
    private fun fallBack(
        now: Nanos,
        landing: Move.Landing,
        validating: Promotion.Validating,
    ): PathStep =
        when (acts.carry(landing.from)) {
            is PathAnswer.Done -> {
                acts.resend(landing.to)
                silence.newPath(now)
                val retry = retryAt(now, validating.failed + 1, validating.cadence)
                val stranded = Move.Stranded(landing.from, landing.to, Unprobed.ValidationFailed, retry, landing.toward)
                if (after(retry) == Attempt.GivenUp) {
                    state.stands(Move.Settled(acts.abandon(stranded)))
                    PathStep.Abandoned
                } else {
                    state.stands(stranded)
                    PathStep.ProbeFailed
                }
            }
            is PathAnswer.Refused -> {
                val anew = Promotion.Validating(validating.failed, facts.cadence(now, validating.cadence.pace))
                state.stands(Move.Landing(landing.from, landing.to, landing.toward, anew))
                PathStep.Steady
            }
        }

    /** An ask the loop has not answered by its [Move.Asked.abandonAt] is given up, its socket closed ([PathActs.abandon]). */
    private fun unanswered(
        now: Nanos,
        asked: Move.Asked,
    ): PathStep {
        if (now.value < asked.abandonAt.value) return PathStep.Steady
        state.stands(Move.Settled(acts.abandon(asked)))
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
        if (stranded.why == Unprobed.ValidationFailed && facts.verdict(stranded.at) == PathVerdict.Validated) {
            return migrate(now, stranded.from, stranded.at, stranded.retry.failed, stranded.toward)
        }
        if (now.value < stranded.retry.due.value) return PathStep.Steady
        if (after(stranded.retry) == Attempt.GivenUp) {
            state.stands(Move.Settled(acts.abandon(stranded)))
            return PathStep.Abandoned
        }
        if (stranded.why == Unprobed.ValidationFailed) {
            val questions = facts.questions()
            // quiche went on by itself: its question is this one, and what begins is only the wait for the answer.
            if (stranded.retry.pace.askedByQuiche(questions)) {
                return begin(now, stranded) { it.at(stranded.retry.askedByQuiche(questions)) }
            }
        }
        acts.supplyIds(stranded.why.supplies())
        val hearing = ears.judge(now)
        return when (stranded.why) {
            Unprobed.MigrationRefused -> migrate(now, stranded.from, stranded.at, stranded.retry.failed, stranded.toward)
            Unprobed.NoSpareId, Unprobed.ValidationFailed -> {
                when (val probed = acts.ask(stranded.at, stranded.toward)) {
                    is PathAnswer.Done -> begin(now, stranded) { it }
                    is PathAnswer.Refused -> {
                        val final = probed.endsMove(hearing) && stranded.toward.need == Need.Required && state.socket is CarryingSocket.Open
                        if (stranded.why == Unprobed.NoSpareId && final) {
                            return PathStep.NoUsablePath
                        }
                        val failed = stranded.retry.failed + 1
                        state.stands(
                            stranded.again(retryAt(now, failed, stranded.retry.pace) { facts.retryAt(now, failed, stranded.retry.pace) }),
                        )
                    }
                }
                PathStep.Reprobed
            }
        }
    }

    /** Another validation of [stranded]'s path begins at [now], with the timers [timed] makes of the usual ones. */
    private inline fun begin(
        now: Nanos,
        stranded: Move.Stranded,
        timed: (Cadence) -> Cadence,
    ): PathStep {
        state.validating()
        val cadence = timed(cadenceToward(now, stranded.toward, stranded.retry.pace))
        state.stands(Move.Probing(stranded.from, stranded.at, stranded.retry.failed, cadence, stranded.toward))
        return PathStep.Reprobed
    }

    /**
     * The timers of a validation starting at [now] of the path [toward] wants, asked at [pace] before: a [Need.Prompt] or [Need.Better] one ends when an answer would be late,
     * unless no socket carries, when a slow path is better than none.
     */
    fun cadenceToward(
        now: Nanos,
        toward: MoveWanted,
        pace: Pace,
    ): Cadence =
        when (hurry(toward)) {
            Hurry.No -> facts.cadence(now, pace)
            Hurry.Yes -> facts.cadence(now, pace).within(now, silence.lateAfter())
        }

    /** Whether the path [toward] wants is given up as soon as its answer is late. */
    private fun hurry(toward: MoveWanted): Hurry =
        when (toward.need) {
            Need.Required, Need.Optional, Need.Ahead -> Hurry.No
            Need.Prompt, Need.Better ->
                when (state.socket) {
                    is CarryingSocket.Open -> Hurry.Yes
                    is CarryingSocket.Gone -> Hurry.No
                }
        }

    private fun follow(
        now: Nanos,
        probing: Move.Probing,
    ): PathStep =
        when (facts.verdict(probing.to)) {
            PathVerdict.Validated ->
                when (state.several.opened(probing)) {
                    Stays.Open -> PathStep.Kept.also { state.stands(Move.Settled(probing.from)) }
                    Stays.No ->
                        when (worth(now, probing)) {
                            Worth.TheMove -> migrate(now, probing.from, probing.to, probing.failed, probing.toward)
                            Worth.Nothing -> {
                                state.stands(Move.Settled(acts.abandon(probing)))
                                PathStep.Abandoned
                            }
                        }
                }
            PathVerdict.Failed -> giveUp(now, probing)
            PathVerdict.Undecided -> tend(now, probing)
            PathVerdict.Unreadable -> PathStep.Steady
        }

    /** Whether the path that answered is one to go on: a [Need.Better] one only if it is better, by its answer to this validation's questions, or nothing else carries. */
    private fun worth(
        now: Nanos,
        probing: Move.Probing,
    ): Worth =
        when (probing.toward.need) {
            Need.Required, Need.Optional, Need.Prompt, Need.Ahead -> Worth.TheMove
            Need.Better ->
                when (state.socket) {
                    is CarryingSocket.Gone -> Worth.TheMove
                    is CarryingSocket.Open -> if (silence.isWorseThan(Span(now - probing.cadence.begunAt))) Worth.TheMove else Worth.Nothing
                }
        }

    private enum class Worth { TheMove, Nothing }

    /** A validation quiche has not decided: abandoned at its cadence's end, else challenged afresh when due (RFC 9000 §8.2.1). */
    private fun tend(
        now: Nanos,
        probing: Move.Probing,
    ): PathStep {
        if (now.value >= probing.cadence.abandonAt.value) return giveUp(now, probing)
        if (now.value < probing.cadence.challengeDue.value) return PathStep.Steady
        return askAgain(now, probing.to, probing.toward, probing.cadence, { giveUp(now, probing) }) {
            Move.Probing(probing.from, probing.to, probing.failed, it, probing.toward)
        }
    }

    /**
     * The path to [to] is due a question at [now]: one is asked, unless quiche asked since the last. Either way it counts
     * for the wait for the next, and the move stands as [next] makes it with the timers from here; [refused] where quiche will not ask.
     */
    private inline fun askAgain(
        now: Nanos,
        to: PathEnd,
        toward: MoveWanted,
        cadence: Cadence,
        refused: () -> PathStep,
        next: (Cadence) -> Move,
    ): PathStep {
        val questions = facts.questions()
        if (cadence.pace.askedByQuiche(questions)) {
            state.stands(next(cadence.at(cadence.pace.asked(now, questions))))
            return PathStep.Steady
        }
        return when (acts.ask(to, toward)) {
            is PathAnswer.Done -> {
                state.stands(next(cadence.at(cadence.pace.asked(now, questions.withOneMore()))))
                PathStep.Challenged
            }
            is PathAnswer.Refused -> refused()
        }
    }

    /**
     * The validation of [probing]'s path ended unanswered: the endpoint keeps the path's id and is probed again later, or,
     * once it is shown to be dead ([Retry.shown]) and the carrying path answers through it, the move is given up ([PathActs.abandon]);
     * a [Need.Prompt] or [Need.Better] one at once while a socket carries, as its answer came too late.
     */
    private fun giveUp(
        now: Nanos,
        probing: Move.Probing,
    ): PathStep {
        val retry = retryAt(now, probing.failed + 1, probing.cadence)
        if (hurry(probing.toward) == Hurry.Yes || after(retry) == Attempt.GivenUp) {
            state.stands(Move.Settled(acts.abandon(probing)))
            return PathStep.Abandoned
        }
        state.stands(Move.Stranded(probing.from, probing.to, Unprobed.ValidationFailed, retry, probing.toward))
        return PathStep.ProbeFailed
    }

    /** quiche migrates to [to]'s validated path, and the loop is asked to promote its socket; one it refuses is retried. */
    private fun migrate(
        now: Nanos,
        from: PathEnd,
        to: PathEnd,
        failed: Int,
        toward: MoveWanted,
    ): PathStep =
        when (acts.carry(to)) {
            is PathAnswer.Done -> {
                val asked = state.several.leaving(from, toward)
                acts.promote(to.socket, asked.leaves(from))
                state.stands(Move.Landing(from, to, toward, asked))
                silence.newPath(now)
                PathStep.Migrated
            }
            is PathAnswer.Refused -> {
                acts.retire(to)
                val retry = Pace.begins(now).let { pace -> retryAt(now, failed + 1, pace) { facts.retryAt(now, failed + 1, pace) } }
                state.stands(Move.Stranded(from, to, Unprobed.MigrationRefused, retry, toward))
                PathStep.Steady
            }
        }
}

/**
 * What the peer is given before a stranded path is tried again. One that never had an id has no probe open, so an id of the client's own
 * is pushed out as when its socket was opened: quiche may have had no room for it then, the peer owing a retirement. One that was asked
 * before may hold the lowest id itself, which is not asked back.
 */
private fun Unprobed.supplies(): PathCommand.SupplyIds =
    when (this) {
        Unprobed.NoSpareId -> PathCommand.SupplyIds.AndPushOut
        Unprobed.ValidationFailed, Unprobed.MigrationRefused -> PathCommand.SupplyIds.Only
    }

/** What becomes of the socket at [from], which this promotion leaves. */
private fun Promotion.Asked.leaves(from: PathEnd): LeftSocket =
    when (this) {
        is Promotion.Asked.Leaving -> LeftSocket.ReadOnly
        is Promotion.Asked.Keeping -> LeftSocket.Open(from.key)
    }
