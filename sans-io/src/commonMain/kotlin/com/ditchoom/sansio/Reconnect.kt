package com.ditchoom.sansio

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import com.ditchoom.outcome.redialAdvice
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A session's reconnect plan: [ReconnectDecide] answers when to dial again after each end, and a budget bounds the
 * dials: more than [dials] within [per] ends the session with [BudgetSpent]. Pure values on the transport's clock; built from [with] or [Never] with `with…` functions.
 */
@ExperimentalSansIoApi
@MustUseReturnValues
public class Reconnect private constructor(
    private val decider: ReconnectDecide,
    /** At most this many dials within [per]. */
    public val dials: Int,
    public val per: Duration,
    /** A link that stays up this long starts the count of ends in a row (the decider's `attempt`) again at 1. */
    public val stableAfter: Duration,
    /** At most one dial the transport's hints cause per this long (a network that flaps is not a dial storm). */
    public val hintPace: Duration,
    /** While the transport says there is no network, dial this often: the timer runs, and the dials spend no budget. */
    public val offlineEvery: Duration,
) {
    /** What the plan says of [end], the [attempt]th in a row as [ReconnectDecide.decide] counts them: the session counts, so a plan around another one passes the number on. */
    internal fun decide(
        end: Failure,
        attempt: Int,
        now: Nanos,
    ): ReconnectDecision = decider.decide(end, attempt, now)

    /**
     * This plan for a replay: its first answers are [said], what the plan of the recorded session answered, in order. A plan may look at the
     * class of an end or at the app's own state, and a recording has neither. After the last of [said] this plan answers itself.
     */
    @InternalSansIoApi
    public fun sayingFirst(said: List<ReconnectDecision>): Reconnect {
        var next = 0
        val replayed =
            ReconnectDecide { end, attempt, now -> if (next < said.size) said[next++] else decider.decide(end, attempt, now) }
        return Reconnect(replayed, dials, per, stableAfter, hintPace, offlineEvery)
    }

    /**
     * This plan with a budget of [dials] dials within [per].
     *
     * @throws BudgetOutOfRange when [dials] is below 1 or [per] is not positive.
     */
    public fun withBudget(
        dials: Int,
        per: Duration,
    ): Reconnect {
        if (dials < 1 || !per.isPositive()) throw BudgetOutOfRange(dials, per)
        return Reconnect(decider, dials, per, stableAfter, hintPace, offlineEvery)
    }

    /** The least time between two dials for [hint] after [last]. */
    internal fun paceOf(
        hint: Redial.Heard.Hint,
        last: Failure,
    ): Duration =
        when (hint) {
            Redial.Heard.AnotherNetwork -> hintPace
            Redial.Heard.DialNow -> if (last.needsAnotherNetwork) maxOf(hintPace, DistrustedPace) else hintPace
        }

    /** This plan, counting ends in a row afresh after a link that stayed up [time]. */
    public fun withStableAfter(time: Duration): Reconnect = Reconnect(decider, dials, per, time, hintPace, offlineEvery)

    /**
     * This plan, dialing for a transport's hint, or because the app asked ([Session.dialNow]), at most once per [pace]. Such a dial
     * spends no budget (the pace bounds them) and counts ends in a row afresh. After a server that was not trusted, on the same network, it
     * is at most once per 15 s, and the count goes on.
     *
     * @throws BudgetOutOfRange when [pace] is not positive.
     */
    public fun withHintPace(pace: Duration): Reconnect {
        if (!pace.isPositive()) throw BudgetOutOfRange(dials, pace)
        return Reconnect(decider, dials, per, stableAfter, pace, offlineEvery)
    }

    /**
     * This plan, dialing every [every] while the transport says there is no network, on the slowest rung. The hint can be
     * wrong, so the session never stops trying.
     *
     * @throws BudgetOutOfRange when [every] is not positive.
     */
    public fun withOfflineEvery(every: Duration): Reconnect {
        if (!every.isPositive()) throw BudgetOutOfRange(dials, every)
        return Reconnect(decider, dials, per, stableAfter, hintPace, every)
    }

    override fun toString(): String =
        "Reconnect($decider, $dials dials per $per, stable after $stableAfter, hints paced $hintPace, offline every $offlineEvery)"

    public companion object {
        private const val DEFAULT_DIALS = 30
        private val DefaultPer: Duration = 60.seconds
        private val DefaultStable: Duration = 10.seconds
        private val DefaultHintPace: Duration = 1.seconds
        private val DefaultOffline: Duration = 30.seconds

        /** The least time between two hinted dials to a server that was not trusted, on one network. */
        private val DistrustedPace: Duration = 15.seconds

        /** [decide] with the default budget (30 dials a minute), a link stable after 10 s, a hinted dial a second at most, and one dial every 30 s while offline. */
        public fun with(decide: ReconnectDecide): Reconnect =
            Reconnect(decide, DEFAULT_DIALS, DefaultPer, DefaultStable, DefaultHintPace, DefaultOffline)

        /** Never dials again: the first end is the session's. */
        public val Never: Reconnect = with(ReconnectDecide { _, _, _ -> ReconnectDecision.GiveUp })

        /**
         * The generic default: gives up on a [Rejected] dial (but see below for one that another network may answer), a protocol
         * violation, our own code having thrown, and our own orderly end (a frame cut short is retried: a dropped link does that); otherwise dials again after 250 ms doubling to 30 s with each end in a row, jittered down to half, deterministically from the time.
         * An answer that says the same dial fails again ([FailureFacts.Retry.NotAsIs] of an [Unavailable]) is no end either: with each such
         * end in a row the wait goes on doubling, to 10 minutes; ends of another kind before them do not count toward it. A dial for a hint ([withHintPace]) starts the count afresh.
         *
         * A [Rejected] dial that says [FailureFacts.Retry.OnNetworkChange] is no end: the server's certificate was not trusted, and what
         * answered may be this network's login page and not the server. It is dialed again after 30 to 60 seconds, doubling to 5 to 10 minutes, and
         * at once for a hint of the network or when the app asks ([Session.dialNow]). Nothing is sent to such a server; each time the session's state says why ([SessionState.Waiting]) and
         * the observer hears it at [Level.Problem]. To end the session there instead, answer [ReconnectDecision.GiveUp] for it in a plan of your own.
         * Each protocol ships its own default over its spec codes.
         */
        public val Exponential: ReconnectDecide = ExponentialBackoff

        /** [Exponential] with the default budget. */
        public val Default: Reconnect = with(Exponential)
    }
}

/** A reconnect budget asked for fewer than one dial or a window that is not positive. */
@ExperimentalSansIoApi
public class BudgetOutOfRange(
    public val dials: Int,
    public val per: Duration,
) : IllegalArgumentException()

/** What sans-io itself answers when a session may work later. Sealed: one leaf so far. */
@ExperimentalSansIoApi
public sealed interface SessionUnavailable : Unavailable

/** A session's dials are spent: [last] was why the link was over, and one more dial would pass [dials] per [per]. */
@ExperimentalSansIoApi
public class BudgetSpent(
    public val last: Failure,
    public val dials: Int,
    public val per: Duration,
) : SessionUnavailable {
    override fun toString(): String = "Failure/Unavailable/Session/BudgetSpent(dials=$dials, per=$per, last=$last)"
}

/** Whether [this] is an answer that says the same dial fails again, or one that only another network may change. */
@OptIn(InternalOutcomeApi::class)
internal val Failure.isDialedSlowly: Boolean get() =
    needsAnotherNetwork ||
        (this is Unavailable && redialAdvice === FailureFacts.Retry.NotAsIs)

/** Whether [this] says that another network may give another answer where this one refuses: what answered may not be the server asked for. */
@OptIn(InternalOutcomeApi::class)
internal val Failure.needsAnotherNetwork: Boolean
    get() =
        when (this) {
            is Rejected -> redialAdvice === FailureFacts.Retry.OnNetworkChange
            is End.Lost -> retry === FailureFacts.Retry.OnNetworkChange
            else -> false
        }

private object ExponentialBackoff : ReconnectDecide {
    private val First = 250.milliseconds.inWholeNanoseconds
    private val Cap = 30.seconds.inWholeNanoseconds

    /** The longest wait after a dial whose answer says that the same dial fails again. */
    private val SlowCap = 10.minutes.inWholeNanoseconds
    private const val MAX_DOUBLINGS = 12

    /** The longest first wait after a server that was not trusted; jittered down to half. Most platforms do not tell when a login page lets us through, so the first looks come soon. */
    private val FirstUntrusted = 1.minutes.inWholeNanoseconds

    override fun decide(
        end: Failure,
        attempt: Int,
        now: Nanos,
    ): ReconnectDecision =
        when {
            end.needsAnotherNetwork -> backoff(attempt, now, doubled(attempt, SlowCap, FirstUntrusted))
            end is Rejected || end is End.Violated || end is End.Threw || end === End.WeFinished -> ReconnectDecision.GiveUp
            // A peer that refused for good (a TLS alert about our certificate) refuses again: dialing on only spends the budget.
            end is End.Lost ->
                if (end.retry === FailureFacts.Retry.NotAsIs) {
                    ReconnectDecision.GiveUp
                } else {
                    backoff(attempt, now, doubled(attempt, Cap))
                }
            else -> backoff(attempt, now, doubled(attempt, if (end.isDialedSlowly) SlowCap else Cap))
        }

    private fun doubled(
        times: Int,
        cap: Long,
        first: Long = First,
    ): Long = minOf(cap, first shl (times - 1).coerceIn(0, MAX_DOUBLINGS))

    private fun backoff(
        attempt: Int,
        now: Nanos,
        full: Long,
    ): ReconnectDecision {
        val half = full / 2
        return ReconnectDecision.retryAt(Nanos(now.raw + half + mix(now.raw xor attempt.toLong()).mod(half + 1)))
    }

    /** SplitMix64's finaliser: a pure spread of the input. */
    private fun mix(x: Long): Long {
        var z = x + -0x61c8864680b583ebL
        z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
        z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
        return z xor (z ushr 31)
    }

    override fun toString(): String = "Reconnect.Exponential"
}
