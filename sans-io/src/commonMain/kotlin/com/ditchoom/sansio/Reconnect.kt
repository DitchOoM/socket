package com.ditchoom.sansio

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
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
    internal fun decide(
        end: Failure,
        attempt: Int,
        now: Nanos,
    ): ReconnectDecision = decider.decide(end, attempt, now)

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

    /** This plan, counting ends in a row afresh after a link that stayed up [time]. */
    public fun withStableAfter(time: Duration): Reconnect = Reconnect(decider, dials, per, time, hintPace, offlineEvery)

    /**
     * This plan, dialing for a transport's hint at most once per [pace]. A hinted dial spends no budget (the pace bounds
     * them) and counts ends in a row afresh.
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

        /** [decide] with the default budget (30 dials a minute), a link stable after 10 s, a hinted dial a second at most, and one dial every 30 s while offline. */
        public fun with(decide: ReconnectDecide): Reconnect =
            Reconnect(decide, DEFAULT_DIALS, DefaultPer, DefaultStable, DefaultHintPace, DefaultOffline)

        /** Never dials again: the first end is the session's. */
        public val Never: Reconnect = with(ReconnectDecide { _, _, _ -> ReconnectDecision.GiveUp })

        /**
         * The generic default: gives up on a [Rejected] dial (an untrusted certificate fails the same way again), a protocol
         * violation, our own code having thrown, and our own orderly end (a frame cut short is retried: a dropped link does that); otherwise dials again after 250 ms doubling to 30 s with each end in a row, jittered down to half, deterministically from the time.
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

private object ExponentialBackoff : ReconnectDecide {
    private val First = 250.milliseconds.inWholeNanoseconds
    private val Cap = 30.seconds.inWholeNanoseconds
    private const val MAX_DOUBLINGS = 7

    override fun decide(
        end: Failure,
        attempt: Int,
        now: Nanos,
    ): ReconnectDecision =
        when (end) {
            is Rejected, is End.Violated, is End.Threw, End.WeFinished -> ReconnectDecision.GiveUp
            else -> {
                val full = minOf(Cap, First shl (attempt - 1).coerceIn(0, MAX_DOUBLINGS))
                val half = full / 2
                ReconnectDecision.retryAt(Nanos(now.raw + half + mix(now.raw xor attempt.toLong()).mod(half + 1)))
            }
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
