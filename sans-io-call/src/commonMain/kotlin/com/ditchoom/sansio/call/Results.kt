@file:MustUseReturnValues

package com.ditchoom.sansio.call

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.ExperimentalSansIoApi

/**
 * One call's answer as an [Interceptor] sees it: a value of type [T], or the [Failure] that says why there is none. The
 * caller gets it as an [Outcome] ([outcome]). Reading a failure here leaves its evidence with the caller's outcome, so
 * every layer may look. Branch with [fold]; build one with [ok] or [failed].
 *
 * Cost: one 16 B holder per answer (none for a success of `Unit` or `null`). It is a class, not a value class, so a
 * suspend function returning it is a tail call: an [Interceptor] that ends in the rest of the chain adds no frame.
 */
@ExperimentalSansIoApi
public sealed class CallResult<out T> {
    /** [ok] with the value, or [failed] with the failure. */
    public inline fun <R> fold(
        ok: (T) -> R,
        failed: (Failure) -> R,
    ): R =
        when (this) {
            is Ok -> ok(value)
            is Failed -> failed(failure)
        }

    /** This answer as the call's caller gets it. */
    public fun outcome(): Outcome<T, Failure> =
        when (this) {
            is Ok -> Outcome.ok(value)
            is Failed -> Outcome.failed(failure)
        }

    /** The call happened and answered [value]; a value that is itself a [Failure] stays a value. */
    public class Ok<out T> internal constructor(
        public val value: T,
    ) : CallResult<T>() {
        override fun equals(other: Any?): Boolean = other is Ok<*> && other.value == value

        override fun hashCode(): Int = value.hashCode()

        override fun toString(): String = "CallResult.ok($value)"
    }

    /** The call did not happen, for [failure]. */
    public class Failed internal constructor(
        public val failure: Failure,
    ) : CallResult<Nothing>() {
        override fun equals(other: Any?): Boolean = other is Failed && other.failure == failure

        override fun hashCode(): Int = failure.hashCode().inv()

        override fun toString(): String = "CallResult.failed($failure)"
    }

    public companion object {
        /** The call happened and answered [value]. A success of `Unit` or `null` is a shared instance. */
        @Suppress("UNCHECKED_CAST")
        public fun <T> ok(value: T): CallResult<T> =
            when {
                value === Unit -> SharedOk.OfUnit as CallResult<T>
                value == null -> SharedOk.OfNull as CallResult<T>
                else -> Ok(value)
            }

        /** The call did not happen, for [failure]. */
        public fun failed(failure: Failure): CallResult<Nothing> = Failed(failure)
    }
}

/** The shared answers: made by [CallResult]'s initialiser, their class and [CallResult] would each initialise the other. */
@ExperimentalSansIoApi
private object SharedOk {
    val OfUnit = CallResult.Ok(Unit)
    val OfNull = CallResult.Ok(null)
}

/** Why a call of any protocol was not made, decided on this side. */
@OptIn(ProtocolAuthor::class)
@ExperimentalSansIoApi
public sealed interface CallFailure : Failure

/** The call failed and was not retried: the [RetryBudget] its calls share is spent. */
@ExperimentalSansIoApi
public object RetryBudgetSpent : CallFailure {
    override val kind: FailureKind get() = FailureKind.busy

    override fun toString(): String = "Failure/Call/RetryBudgetSpent"
}
