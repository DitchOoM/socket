package com.ditchoom.sansio.call

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Failure
import com.ditchoom.sansio.FailureKind
import com.ditchoom.sansio.NeverThis
import kotlin.coroutines.cancellation.CancellationException
import kotlin.jvm.JvmInline

/**
 * One call's answer: a value of type [T], or why the call did not happen, a failure of the operation's own type [F]
 * (a publish answers a `PublishFailure`, never a `SubscribeFailure`). [F] is the protocol's sealed type, and each of its
 * leaves implements exactly one of [com.ditchoom.sansio.NotNow], [com.ditchoom.sansio.Gone] and [NeverThis]; it does
 * not extend [Failure] itself, which is sealed to sans-io (Kotlin lets no other module extend a sealed interface). A success allocates nothing beyond [T]; a
 * failure carries one small holder. Branch with [fold]; a `when` over the failure's three groups (`NotNow`, `Gone`,
 * `NeverThis`) is exhaustive, and a `when` over its own sealed leaves is too.
 *
 * Generated methods return either this or `T`, chosen by the declared return type: the `T` form throws the protocol's
 * [CallException] built from the same failure.
 */
@ExperimentalSansIoApi
@JvmInline
public value class CallResult<out T, out F : Any> private constructor(
    private val raw: Any,
) {
    /** [ok] with the value, or [failed] with the failure. A thin shim over non-inline members. */
    public inline fun <R> fold(
        ok: (T) -> R,
        failed: (F) -> R,
    ): R = if (isFailed()) failed(failure()) else ok(value())

    @PublishedApi
    internal fun isFailed(): Boolean = raw is Failed

    @PublishedApi
    @Suppress("UNCHECKED_CAST")
    internal fun failure(): F = (raw as Failed).failure as F

    @PublishedApi
    @Suppress("UNCHECKED_CAST")
    internal fun value(): T = (if (raw === NullValue) null else raw) as T

    override fun toString(): String = if (isFailed()) "CallResult.failed(${failure()})" else "CallResult.ok(${value()})"

    /** A failure as the result holds it; a value that is itself a [Failure] stays a value. */
    private class Failed(
        val failure: Any,
    )

    /** The success value `null`: the holder is never null, so a suspend function returns it unboxed. */
    private object NullValue

    public companion object {
        /** The call happened and answered [value]. */
        public fun <T> ok(value: T): CallResult<T, Nothing> = CallResult(value ?: NullValue)

        /** The call did not happen, for [failure]. */
        public fun <F : Any> failed(failure: F): CallResult<Nothing, F> = CallResult(Failed(failure))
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
) : NeverThis {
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
