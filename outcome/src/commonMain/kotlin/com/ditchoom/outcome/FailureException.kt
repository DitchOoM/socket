package com.ditchoom.outcome

import kotlin.coroutines.cancellation.CancellationException

/**
 * Whether a throwable is one of ours: a module's final exception that carries a [Failure]. Implemented by every
 * module's exception (`TransportException`, `TcpException`...).
 */
public interface FailureException {
    /** The failure this exception carries. */
    public val failure: Failure
}

/** The answer of [failureFacts]: one of our failures, or "not one of ours". */
public sealed interface FactsOf {
    /** The throwable is one of ours, and [failure] is what it carries. */
    public class Ours(
        public val failure: Failure,
    ) : FactsOf {
        override fun equals(other: Any?): Boolean = other is Ours && failure == other.failure

        override fun hashCode(): Int = failure.hashCode()

        override fun toString(): String = "FactsOf.Ours($failure)"
    }

    /** The throwable is not one of ours (a defect elsewhere, a platform exception, or a cancellation). */
    public object NotOurs : FactsOf {
        override fun toString(): String = "FactsOf.NotOurs"
    }
}

/**
 * The failure this throwable carries if it is one of ours. A [CancellationException] is never ours: it is not a failure and passes
 * through untouched, so catch sites rethrow it before asking.
 */
public fun Throwable.failureFacts(): FactsOf =
    when (this) {
        is CancellationException -> FactsOf.NotOurs
        is FailureException -> FactsOf.Ours(failure)
        else -> FactsOf.NotOurs
    }
