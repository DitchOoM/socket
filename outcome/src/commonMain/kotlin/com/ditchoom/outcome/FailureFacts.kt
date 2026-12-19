package com.ditchoom.outcome

import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * The three facts every failure of every module carries, set on each fine leaf and never inherited:
 *
 * - [state]: what is left of the connection or exchange ([NeverOpened], [Ended] or [StillUsable]), and how far what was sent got;
 * - [cause]: who or what is behind it ([Cause]);
 * - [retry]: what trying again can honestly promise ([Retry]).
 *
 * A module's failure tree (`TransportFailure`, `TcpFailure`...) is a sealed interface under this one, nested coarse to fine, and
 * its leaves are `data class` or `data object`. A caller matches the fine leaf for the detail and reads the facts for the policy:
 *
 * ```
 * when (val retry = failure.retry) {
 *     Retry.Transient -> backoffAndRedial()
 *     Retry.OnNetworkChange -> waitForNetworkOrBackoff()
 *     is Retry.PeerSaid.After -> delay(retry.wait)
 *     Retry.PeerSaid.Elsewhere -> redirect()
 *     Retry.NotAsIs -> giveUp()
 * }
 * ```
 *
 * Facts are consistent across modules, so one retry policy and one observer read every failure alike. The set is decided for
 * alpha10 and is re-checked against real callers before beta.
 */
public interface FailureFacts {
    /** What is left of the connection or exchange, and how far what was sent got. */
    public val state: State

    /** Who or what is behind the failure. */
    public val cause: Cause

    /** What trying again can honestly promise. */
    public val retry: Retry

    /**
     * What is left of the connection or exchange. [Delivery] is inside [Ended] and [StillUsable], so [NeverOpened] can never
     * claim that anything was acknowledged.
     */
    public sealed interface State {
        /** The open phase failed: no connection or exchange exists, and nothing was sent. */
        public data object NeverOpened : State

        /** The connection or exchange is over; [delivery] says how far what was sent got. */
        public data class Ended(
            public val delivery: DeliveryAtFailure,
        ) : State

        /** The connection or exchange goes on; this call failed, and [delivery] says how far what it sent got. */
        public data class StillUsable(
            public val delivery: DeliveryAtFailure,
        ) : State
    }

    /** Who or what is behind a failure. */
    public sealed interface Cause {
        /** The peer said no, or went away, or broke the rules. */
        public data object Peer : Cause

        /** The path between the two ends: no route, a lost link, a reset on the way. */
        public data object Network : Cause

        /** Trust: a certificate, a pin, an identity. */
        public data object Trust : Cause

        /** A deadline passed. */
        public data object Time : Cause

        /** The caller used the API in a way that cannot work (closed it, then used it; a bad configuration). */
        public data object Caller : Cause

        /** This device or process: a resource ran out, the platform refused, a setting withholds access. */
        public data object Local : Cause

        /** The library broke one of its own invariants. */
        public data object Defect : Cause
    }

    /** What trying again can honestly promise. A signal from the OS is a hint for these, never a reason to give up. */
    public sealed interface Retry {
        /** The same call may succeed if tried again after a backoff. */
        public data object Transient : Retry

        /** Try again when the network changes, or after a backoff, whichever comes first. */
        public data object OnNetworkChange : Retry

        /** The peer said what to do. */
        public sealed interface PeerSaid : Retry {
            /** Try again after [wait]. */
            public data class After(
                public val wait: Duration,
            ) : PeerSaid

            /** Try somewhere else. */
            public data object Elsewhere : PeerSaid
        }

        /** The same call fails the same way; change the call, the configuration or the trust first. */
        public data object NotAsIs : Retry
    }
}

/**
 * How far what was sent got when a failure ended or interrupted it: the three words every protocol shares from [Delivery], closed
 * here so that a `when` is exhaustive.
 */
public sealed interface DeliveryAtFailure : Delivery {
    /** Nothing left the library; sending it again cannot duplicate it. */
    public data object NotSent : DeliveryAtFailure, Delivery.Undelivered.NotSent

    /** It left, and may have arrived; sending it again may duplicate it. */
    public data object SentNoAck : DeliveryAtFailure, Delivery.Undelivered.SentNoAck

    /** The peer's same layer acknowledged it. */
    public data object Acked : DeliveryAtFailure, Delivery.Delivered.Acked
}

/**
 * Whether a throwable is one of ours: a module's final exception that carries a [FailureFacts] failure. Implemented by every
 * module's exception (`TransportException`, `TcpException`...).
 */
public interface FailureException {
    /** The failure this exception carries. */
    public val failure: FailureFacts
}

/** The answer of [failureFacts]: the facts of one of our failures, or "not one of ours". */
public sealed interface FactsOf {
    /** The throwable is one of ours, and [failure] is what it carries. */
    public data class Ours(
        public val failure: FailureFacts,
    ) : FactsOf

    /** The throwable is not one of ours (a defect elsewhere, a platform exception, or a cancellation). */
    public data object NotOurs : FactsOf
}

/**
 * The facts of this throwable if it is one of ours. A [CancellationException] is never ours: it is not a failure and passes
 * through untouched, so catch sites rethrow it before asking.
 */
public fun Throwable.failureFacts(): FactsOf =
    when (this) {
        is CancellationException -> FactsOf.NotOurs
        is FailureException -> FactsOf.Ours(failure)
        else -> FactsOf.NotOurs
    }
