package com.ditchoom.sansio.call

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Failure
import com.ditchoom.sansio.FailureKind
import com.ditchoom.sansio.Nanos
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How [retry] repeats a call: at most [attempts] tries in all, waiting [first] before the second and doubling up to
 * [cap], each wait shortened by up to [jitter] of itself, within a [budget] shared by every call of the interceptor.
 * Built from [Default] with `with…` functions.
 */
@ExperimentalSansIoApi
public class RetryPolicy private constructor(
    /** Tries in all, the first included. */
    public val attempts: Int,
    /** The wait before the second try. */
    public val first: Duration,
    /** The longest wait. */
    public val cap: Duration,
    /** The share of each wait taken off at random (deterministic from the call and the time), 0 to 1. */
    public val jitter: Double,
    /** The share of calls that may be retried. */
    public val budget: RetryBudget,
) {
    /**
     * This policy with [attempts] tries in all.
     *
     * @throws RetryPolicyOutOfRange when [attempts] is below 1.
     */
    public fun withAttempts(attempts: Int): RetryPolicy {
        if (attempts < 1) throw RetryPolicyOutOfRange(RetrySetting.Attempts)
        return RetryPolicy(attempts, first, cap, jitter, budget)
    }

    /**
     * This policy waiting [first] before the second try, doubling up to [cap].
     *
     * @throws RetryPolicyOutOfRange when [first] is negative or [cap] is less than [first].
     */
    public fun withBackoff(
        first: Duration,
        cap: Duration,
    ): RetryPolicy {
        if (first.isNegative() || cap < first) throw RetryPolicyOutOfRange(RetrySetting.Backoff)
        return RetryPolicy(attempts, first, cap, jitter, budget)
    }

    /**
     * This policy shortening each wait by up to [share] of itself.
     *
     * @throws RetryPolicyOutOfRange when [share] is outside 0 to 1.
     */
    public fun withJitter(share: Double): RetryPolicy {
        if (!(share >= 0.0 && share <= 1.0)) throw RetryPolicyOutOfRange(RetrySetting.Jitter)
        return RetryPolicy(attempts, first, cap, share, budget)
    }

    /** This policy within [budget]. */
    public fun withBudget(budget: RetryBudget): RetryPolicy = RetryPolicy(attempts, first, cap, jitter, budget)

    override fun toString(): String = "RetryPolicy($attempts attempts, $first doubling to $cap, jitter $jitter, $budget)"

    public companion object {
        /** Three tries, 100 ms doubling to 5 s, half of each wait jittered, within [RetryBudget.Default]. */
        public val Default: RetryPolicy = RetryPolicy(3, 100.milliseconds, 5.seconds, 0.5, RetryBudget.Default)
    }
}

/**
 * How many retries the calls of one interceptor may make: within any [window], retries up to [percent] percent of the
 * calls made in it, and at least [minimum] whatever the calls. Past it a call is not retried and fails
 * [FailureKind.RetryBudgetExhausted]. Built from [Default] with `with…` functions.
 */
@ExperimentalSansIoApi
public class RetryBudget private constructor(
    public val percent: Int,
    public val window: Duration,
    public val minimum: Int,
) {
    /**
     * This budget allowing retries of [percent] percent of the calls.
     *
     * @throws RetryPolicyOutOfRange when [percent] is outside 0 to 1000.
     */
    public fun withPercent(percent: Int): RetryBudget {
        if (percent !in 0..MAX_PERCENT) throw RetryPolicyOutOfRange(RetrySetting.BudgetPercent)
        return RetryBudget(percent, window, minimum)
    }

    /**
     * This budget counting calls and retries over the last [window].
     *
     * @throws RetryPolicyOutOfRange when [window] is shorter than ten milliseconds.
     */
    public fun withWindow(window: Duration): RetryBudget {
        if (window < MIN_WINDOW) throw RetryPolicyOutOfRange(RetrySetting.BudgetWindow)
        return RetryBudget(percent, window, minimum)
    }

    /**
     * This budget allowing at least [minimum] retries per window.
     *
     * @throws RetryPolicyOutOfRange when [minimum] is negative.
     */
    public fun withMinimum(minimum: Int): RetryBudget {
        if (minimum < 0) throw RetryPolicyOutOfRange(RetrySetting.BudgetMinimum)
        return RetryBudget(percent, window, minimum)
    }

    override fun toString(): String = "RetryBudget($percent% per $window, minimum $minimum)"

    public companion object {
        private const val MAX_PERCENT = 1000
        private val MIN_WINDOW = 10.milliseconds

        /** Retries up to 20 % of the calls in any 10 s, and at least 3. */
        public val Default: RetryBudget = RetryBudget(20, 10.seconds, 3)
    }
}

/** Which setting of a [RetryPolicy] or [RetryBudget] was refused. An open set. */
@ExperimentalSansIoApi
@kotlin.jvm.JvmInline
public value class RetrySetting private constructor(
    public val id: Int,
) {
    override fun toString(): String =
        when (this) {
            Attempts -> "Attempts"
            Backoff -> "Backoff"
            Jitter -> "Jitter"
            BudgetPercent -> "BudgetPercent"
            BudgetWindow -> "BudgetWindow"
            else -> "BudgetMinimum"
        }

    public companion object {
        public val Attempts: RetrySetting = RetrySetting(1)
        public val Backoff: RetrySetting = RetrySetting(2)
        public val Jitter: RetrySetting = RetrySetting(3)
        public val BudgetPercent: RetrySetting = RetrySetting(4)
        public val BudgetWindow: RetrySetting = RetrySetting(5)
        public val BudgetMinimum: RetrySetting = RetrySetting(6)
    }
}

/** A `with…` of [RetryPolicy] or [RetryBudget] was given a value outside the range of [setting]. */
@ExperimentalSansIoApi
public class RetryPolicyOutOfRange(
    public val setting: RetrySetting,
) : IllegalArgumentException()

/**
 * An [Around] that repeats a call by [policy], waiting on [clock] (the session's transport clock, so a virtual clock
 * moves the backoff with everything else). It repeats only a [Failure.Unavailable] failure, and only when the peer said it did not
 * act on the call ([FailureKind.NotProcessed]) or the call is [ReplaySafety.Safe]. Every call counts toward the budget;
 * a retry the budget does not allow fails the call with the protocol's own failure of kind
 * [FailureKind.RetryBudgetExhausted]. Past [RetryPolicy.attempts] the last failure is the answer. Build one per client:
 * its budget is shared by every call it wraps.
 */
@ExperimentalSansIoApi
public fun retry(
    policy: RetryPolicy,
    clock: Clock,
): Around = Retrying(policy, clock)

private class Retrying(
    private val policy: RetryPolicy,
    private val clock: Clock,
) : Around {
    private val budget = BudgetCounter(policy.budget)
    private val firstNanos = policy.first.inWholeNanoseconds
    private val capNanos = policy.cap.inWholeNanoseconds

    override suspend fun <R, F : Any> around(
        call: CallInfo,
        attempt: Attempt<R, F>,
    ): CallResult<R, F> {
        budget.deposit(clock.now().raw)
        var tries = 1
        while (true) {
            val result = attempt.run()
            val failure = result.fold({ return result }, { it })
            if (tries >= policy.attempts || !repeatable(failure, call)) return result
            val now = clock.now().raw
            if (!budget.withdraw(now)) return CallResult.failed(attempt.failure(FailureKind.RetryBudgetExhausted))
            clock.sleepUntil(Nanos(now + wait(tries, call, now)))
            tries++
        }
    }

    private fun repeatable(
        failure: Any,
        call: CallInfo,
    ): Boolean = failure is Failure.Unavailable && (failure.kind == FailureKind.NotProcessed || call.replay == ReplaySafety.Safe)

    /** The wait before try [tries] + 1: doubled per try up to the cap, then shortened by the jitter share. */
    private fun wait(
        tries: Int,
        call: CallInfo,
        now: Long,
    ): Long {
        var full = firstNanos
        for (i in 1 until tries) {
            if (full >= capNanos / 2) {
                full = capNanos
                break
            }
            full *= 2
        }
        full = minOf(full, capNanos)
        val spread = (full * policy.jitter).toLong()
        if (spread <= 0) return full
        return full - mix(call.id.raw * 31 + tries xor now).mod(spread + 1)
    }

    override fun toString(): String = "retry($policy)"

    private companion object {
        /** SplitMix64's finaliser: a pure spread of the input. */
        fun mix(x: Long): Long {
            var z = x + -0x61c8864680b583ebL
            z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
            z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
            return z xor (z ushr 31)
        }
    }
}
