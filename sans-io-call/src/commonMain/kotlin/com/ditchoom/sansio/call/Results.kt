package com.ditchoom.sansio.call

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Failure
import com.ditchoom.sansio.FailureKind
import kotlin.coroutines.cancellation.CancellationException

/**
 * One call's answer: a value of type [T], or why the call did not happen, a failure of the operation's own type [F]
 * (a publish answers a `PublishFailure`, never a `SubscribeFailure`). [F] is the protocol's sealed type, and each of its
 * leaves implements exactly one of [Failure.Unavailable], [Failure.Closed] and [Failure.Rejected]; it does not extend
 * [Failure] itself, which is sealed to sans-io (Kotlin lets no other module extend a sealed interface). Branch with
 * [fold]; a `when` over the three groups is exhaustive, and a `when` over the protocol's own sealed leaves is too.
 *
 * Cost: one 16 B holder per answer (none for a success of `Unit` or `null`). It is a class, not a value class, so a
 * suspend function returning it is a tail call: an [Around] that ends in the rest of the chain adds no frame.
 *
 * Generated methods return either this or `T`, chosen by the declared return type: the `T` form throws the protocol's
 * [CallException] built from the same failure.
 */
@ExperimentalSansIoApi
public sealed class CallResult<out T, out F : Any> {
    /** [ok] with the value, or [failed] with the failure. */
    public inline fun <R> fold(
        ok: (T) -> R,
        failed: (F) -> R,
    ): R =
        when (this) {
            is Ok -> ok(value)
            is Failed -> failed(failure)
        }

    /** The call happened and answered [value]; a value that is itself a [Failure] stays a value. */
    @PublishedApi
    internal class Ok<out T>(
        @PublishedApi internal val value: T,
    ) : CallResult<T, Nothing>() {
        override fun equals(other: Any?): Boolean = other is Ok<*> && other.value == value

        override fun hashCode(): Int = value.hashCode()

        override fun toString(): String = "CallResult.ok($value)"
    }

    /** The call did not happen, for [failure]. */
    @PublishedApi
    internal class Failed<out F : Any>(
        @PublishedApi internal val failure: F,
    ) : CallResult<Nothing, F>() {
        override fun equals(other: Any?): Boolean = other is Failed<*> && other.failure == failure

        override fun hashCode(): Int = failure.hashCode().inv()

        override fun toString(): String = "CallResult.failed($failure)"
    }

    public companion object {
        private val OkUnit = Ok(Unit)
        private val OkNull = Ok(null)

        /** The call happened and answered [value]. A success of `Unit` or `null` is a shared instance. */
        @Suppress("UNCHECKED_CAST")
        public fun <T> ok(value: T): CallResult<T, Nothing> =
            when {
                value === Unit -> OkUnit as CallResult<T, Nothing>
                value == null -> OkNull as CallResult<T, Nothing>
                else -> Ok(value)
            }

        /** The call did not happen, for [failure]. */
        public fun <F : Any> failed(failure: F): CallResult<Nothing, F> = Failed(failure)
    }
}

/**
 * The exception a generated method that returns `T` throws: each protocol subclasses it once, carrying the operation's
 * typed [failure]. A network outcome is never thrown any other way, and a cancellation is never wrapped in one.
 */
@ExperimentalSansIoApi
public abstract class CallException : Exception() {
    /** Why the call did not happen. */
    public abstract val failure: Failure
}

/**
 * User code handling the call threw [cause]: the one failure that carries a `Throwable`. Never a cancellation, which
 * is how a coroutine stops, not a failure.
 *
 * @throws CancellationIsNotAFailure when [cause] is a [CancellationException].
 */
@ExperimentalSansIoApi
public class HandlerFailed(
    public val cause: Throwable,
) : Failure.Rejected {
    init {
        if (cause is CancellationException) throw CancellationIsNotAFailure(cause)
    }

    override val kind: FailureKind get() = FailureKind.HandlerFailed

    override fun toString(): String = "HandlerFailed($cause)"
}

/** A [HandlerFailed] was asked to carry [cancellation]: cancellation propagates, it is never a failure. */
@ExperimentalSansIoApi
public class CancellationIsNotAFailure(
    public val cancellation: CancellationException,
) : IllegalArgumentException()
