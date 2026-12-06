package com.ditchoom.sansio

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A session's reconnect plan: [ReconnectDecide] answers when to dial again after each end, and a budget bounds the
 * dials: more than [dials] within [per] ends the session with `End.Failed.Bound.Other(RetryBudgetExhausted)`, its
 * detail a [BudgetSpent]. Pure values on the transport's clock; built from [with] or [Never] with `with…` functions.
 */
@ExperimentalSansIoApi
@MustUseReturnValues
public class Reconnect<in C> private constructor(
    private val decider: ReconnectDecide<C>,
    /** At most this many dials within [per]. */
    public val dials: Int,
    public val per: Duration,
    /** A link that stays up this long starts the count of ends in a row (the decider's `attempt`) again at 1. */
    public val stableAfter: Duration,
) {
    internal fun decide(
        end: End<C>,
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
    ): Reconnect<C> {
        if (dials < 1 || !per.isPositive()) throw BudgetOutOfRange(dials, per)
        return Reconnect(decider, dials, per, stableAfter)
    }

    /** This plan, counting ends in a row afresh after a link that stayed up [time]. */
    public fun withStableAfter(time: Duration): Reconnect<C> = Reconnect(decider, dials, per, time)

    override fun toString(): String = "Reconnect($decider, $dials dials per $per, stable after $stableAfter)"

    public companion object {
        private const val DEFAULT_DIALS = 30
        private val DefaultPer: Duration = 60.seconds
        private val DefaultStable: Duration = 10.seconds

        /** [decide] with the default budget (30 dials a minute) and a link stable after 10 s. */
        public fun <C> with(decide: ReconnectDecide<C>): Reconnect<C> = Reconnect(decide, DEFAULT_DIALS, DefaultPer, DefaultStable)

        /** Never dials again: the first end is the session's. Fits a session of any code type. */
        public val Never: Reconnect<Any?> = with(ReconnectDecide { _, _, _ -> ReconnectDecision.GiveUp })

        /**
         * The generic default: gives up on a protocol violation and on our own orderly end; otherwise dials again after
         * 250 ms doubling to 30 s with each end in a row, jittered down to half, deterministically from the time.
         * Each protocol ships its own default over its spec codes. Fits a session of any code type.
         */
        public val Exponential: ReconnectDecide<Any?> = ExponentialBackoff

        /** [Exponential] with the default budget. Fits a session of any code type. */
        public val Default: Reconnect<Any?> = with(Exponential)
    }
}

/** A reconnect budget asked for fewer than one dial or a window that is not positive. */
@ExperimentalSansIoApi
public class BudgetOutOfRange(
    public val dials: Int,
    public val per: Duration,
) : IllegalArgumentException()

/** Why a session ended `RetryBudgetExhausted`: [last] ended the link, and one more dial would pass [dials] per [per]. */
@ExperimentalSansIoApi
public class BudgetSpent(
    public val last: End<*>,
    public val dials: Int,
    public val per: Duration,
) : EndDetail {
    override fun toString(): String = "BudgetSpent($dials dials per $per, last $last)"
}

private object ExponentialBackoff : ReconnectDecide<Any?> {
    private val First = 250.milliseconds.inWholeNanoseconds
    private val Cap = 30.seconds.inWholeNanoseconds
    private const val MAX_DOUBLINGS = 7

    override fun decide(
        end: End<Any?>,
        attempt: Int,
        now: Nanos,
    ): ReconnectDecision =
        when (end) {
            is End.Failed.Protocol, End.ByUs.Finished -> ReconnectDecision.GiveUp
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
