@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.after
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.time.Duration

/**
 * Runs [block] for at most [budget] on this clock, and says in place what an elapsed budget means: [elapsed] runs, and its
 * value (an outcome, a thrown failure, a plain value) is the result. No wrapper object, no null for "ran out": a block that
 * returns null is a block that returned null.
 *
 * Two rules, each a forced-order test: the caller's own cancellation is never taken for an elapsed budget (it propagates), and
 * an answer that arrives in the same moment as the budget wins (the budget is one claim on the call, and the first to take it
 * decides).
 *
 * On the process's own clock this is `withTimeoutOrNull` (the dispatcher's timer, nothing more allocated); on any other clock the
 * wait is that clock's [Clock.wakeAt], so a simulation's virtual time and a recording's clock decide it. This is the one place a
 * production source bounds a wait (`CoreDefaultsCheck` rule W).
 */
@InternalIoApi
suspend inline fun <T> Clock.within(
    budget: Duration,
    elapsed: () -> T,
    crossinline block: suspend () -> T,
): T {
    // The process clock's path is written out here, so the block is the one lambda withTimeoutOrNull takes: nothing wraps it.
    val answer: Any =
        if (this is TimerClock && budget.isFinite()) {
            withTimeoutOrNull(budget) { block() ?: NullAnswer } ?: BudgetElapsed
        } else {
            withinOrElapsed(budget) { block() }
        }
    @Suppress("UNCHECKED_CAST")
    return when {
        answer === BudgetElapsed -> elapsed()
        answer === NullAnswer -> null as T
        else -> answer as T
    }
}

/**
 * [within] for a [Deadline.Within], as the caller holds it: its duration is read where the timer is armed, not kept in a local.
 *
 * A caller's continuation keeps every local an inlined body declares, so the [Duration] form puts a spilled `long` (8 bytes more in each
 * suspended exchange) into it. A caller whose deadline may also be [Deadline.UntilClosed] awaits directly in that case (nothing is armed,
 * and no lambda is made for it), and calls this one for the other; it reads its option twice and keeps no copy.
 */
@InternalIoApi
suspend inline fun <T> Clock.within(
    deadline: Deadline.Within,
    elapsed: () -> T,
    crossinline block: suspend () -> T,
): T {
    val answer: Any =
        if (this is TimerClock && deadline.duration.isFinite()) {
            withTimeoutOrNull(deadline.duration) { block() ?: NullAnswer } ?: BudgetElapsed
        } else {
            withinOrElapsed(deadline.duration) { block() }
        }
    @Suppress("UNCHECKED_CAST")
    return when {
        answer === BudgetElapsed -> elapsed()
        answer === NullAnswer -> null as T
        else -> answer as T
    }
}

/** A clock whose waits are the dispatcher's own timer: `within` on it is `withTimeoutOrNull`, with nothing between. */
@EngineApi
interface TimerClock : Clock

/** What [within] returns for a budget that ran out. */
@PublishedApi
internal object BudgetElapsed

/** What [within] returns for a block that returned null (a result is never null here). */
@PublishedApi
internal object NullAnswer

@PublishedApi
internal suspend fun <T> Clock.withinOrElapsed(
    budget: Duration,
    block: suspend () -> T,
): Any =
    if (budget.isInfinite()) {
        // No budget: nothing is armed (an infinite wait costs no timer, on any clock).
        block() ?: NullAnswer
    } else if (this is TimerClock) {
        // The dispatcher's own timer: what withTimeout is, with nothing between.
        withTimeoutOrNull(budget) { block() ?: NullAnswer } ?: BudgetElapsed
    } else {
        withinOnThisClock(budget, block)
    }

internal const val OPEN = 0
internal const val ANSWERED = 1
internal const val ELAPSED = 2

/** The cancellation a budget that ran out on a non-process clock ends its block with: what `TimeoutCancellationException` is for the process clock. */
@InternalIoApi
class BudgetElapsedCancellation : CancellationException("the budget elapsed")

/** A cancel that is a deadline of this call's own (either clock's), not the caller's: an expired write, not a cancelled one. */
@InternalIoApi
fun Throwable?.isElapsedBudget(): Boolean = this is TimeoutCancellationException || this is BudgetElapsedCancellation

/** The one claim on a call and the wake that makes it: the budget's ring or the answer, whichever takes it first. */
internal open class Claim : LaneWake {
    val state = AtomicInt(OPEN)
    lateinit var scope: CoroutineScope

    /** The answer's turn: true when it took the claim (the budget had not rung), false when the budget already had. */
    fun answered(): Boolean = answeredBy()

    /** The one step that takes the claim (a seam for the model that proves it needs to be a compare-and-set). */
    internal open fun answeredBy(): Boolean = state.compareAndSet(OPEN, ANSWERED)

    override fun wake() {
        if (state.compareAndSet(OPEN, ELAPSED)) {
            if (::scope.isInitialized) {
                scope.cancel(BudgetElapsedCancellation())
            }
        }
    }
}

private suspend fun <T> Clock.withinOnThisClock(
    budget: Duration,
    block: suspend () -> T,
): Any {
    val claim = Claim()
    val outcome =
        try {
            coroutineScope {
                claim.scope = this
                val timer = wakeAt(now().after(budget), coroutineContext, claim)
                try {
                    val answer = block()
                    // The answer takes the claim here: a timer that fires after this finds it taken and does nothing.
                    if (claim.answered()) (answer ?: NullAnswer) else BudgetElapsed
                } finally {
                    timer.cancel()
                }
            }
        } catch (e: CancellationException) {
            // Only the budget's own cancel, with the caller still going, is "elapsed"; the caller's is passed on.
            if (claim.state.load() == ELAPSED && currentCoroutineContext().isActive) BudgetElapsed else throw e
        }
    return outcome
}
