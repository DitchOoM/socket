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
 * its leaves are `data class` or `data object` (the facts types here are plain objects and classes with their own `equals`, as a sans-io module requires). A caller matches the fine leaf for the detail and reads the facts for the policy:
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
        public object NeverOpened : State {
            override fun toString(): String = "FailureFacts.State.NeverOpened"
        }

        /** The connection or exchange is over; [delivery] says how far what was sent got. */
        public class Ended(
            public val delivery: DeliveryAtFailure,
        ) : State {
            override fun equals(other: Any?): Boolean = other is Ended && delivery == other.delivery

            override fun hashCode(): Int = delivery.hashCode()

            override fun toString(): String = "FailureFacts.State.Ended($delivery)"
        }

        /** The connection or exchange goes on; this call failed, and [delivery] says how far what it sent got. */
        public class StillUsable(
            public val delivery: DeliveryAtFailure,
        ) : State {
            override fun equals(other: Any?): Boolean = other is StillUsable && delivery == other.delivery

            override fun hashCode(): Int = delivery.hashCode()

            override fun toString(): String = "FailureFacts.State.StillUsable($delivery)"
        }
    }

    /** Who or what is behind a failure. */
    public sealed interface Cause {
        /** The peer said no, or went away, or broke the rules. */
        public object Peer : Cause {
            override fun toString(): String = "FailureFacts.Cause.Peer"
        }

        /** The path between the two ends: no route, a lost link, a reset on the way. */
        public object Network : Cause {
            override fun toString(): String = "FailureFacts.Cause.Network"
        }

        /** Trust: a certificate, a pin, an identity. */
        public object Trust : Cause {
            override fun toString(): String = "FailureFacts.Cause.Trust"
        }

        /** A deadline passed. */
        public object Time : Cause {
            override fun toString(): String = "FailureFacts.Cause.Time"
        }

        /** The caller used the API in a way that cannot work (closed it, then used it; a bad configuration). */
        public object Caller : Cause {
            override fun toString(): String = "FailureFacts.Cause.Caller"
        }

        /** This device or process: a resource ran out, the platform refused, a setting withholds access. */
        public object Local : Cause {
            override fun toString(): String = "FailureFacts.Cause.Local"
        }

        /** The library broke one of its own invariants. */
        public object Defect : Cause {
            override fun toString(): String = "FailureFacts.Cause.Defect"
        }
    }

    /** What trying again can honestly promise. A signal from the OS is a hint for these, never a reason to give up. */
    public sealed interface Retry {
        /** The same call may succeed if tried again after a backoff. */
        public object Transient : Retry {
            override fun toString(): String = "FailureFacts.Retry.Transient"
        }

        /** Try again when the network changes, or after a backoff, whichever comes first. */
        public object OnNetworkChange : Retry {
            override fun toString(): String = "FailureFacts.Retry.OnNetworkChange"
        }

        /** The peer said what to do. */
        public sealed interface PeerSaid : Retry {
            /** Try again after [wait]. */
            public class After(
                public val wait: Duration,
            ) : PeerSaid {
                override fun equals(other: Any?): Boolean = other is After && wait == other.wait

                override fun hashCode(): Int = wait.hashCode()

                override fun toString(): String = "FailureFacts.Retry.PeerSaid.After($wait)"
            }

            /** Try somewhere else. */
            public object Elsewhere : PeerSaid {
                override fun toString(): String = "FailureFacts.Retry.PeerSaid.Elsewhere"
            }
        }

        /** The same call fails the same way; change the call, the configuration or the trust first. */
        public object NotAsIs : Retry {
            override fun toString(): String = "FailureFacts.Retry.PeerSaid.NotAsIs"
        }
    }
}

/**
 * How far what was sent got when a failure ended or interrupted it: the three words every protocol shares from [Delivery], closed
 * here so that a `when` is exhaustive.
 */
public sealed interface DeliveryAtFailure : Delivery {
    /** Nothing left the library; sending it again cannot duplicate it. */
    public object NotSent : DeliveryAtFailure, Delivery.Undelivered.NotSent {
        override fun toString(): String = "DeliveryAtFailure.NotSent"
    }

    /** It left, and may have arrived; sending it again may duplicate it. */
    public object SentNoAck : DeliveryAtFailure, Delivery.Undelivered.SentNoAck {
        override fun toString(): String = "DeliveryAtFailure.SentNoAck"
    }

    /** The peer's same layer acknowledged it. */
    public object Acked : DeliveryAtFailure, Delivery.Delivered.Acked {
        override fun toString(): String = "DeliveryAtFailure.Acked"
    }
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
    public class Ours(
        public val failure: FailureFacts,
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
 * The facts of this throwable if it is one of ours. A [CancellationException] is never ours: it is not a failure and passes
 * through untouched, so catch sites rethrow it before asking.
 */
public fun Throwable.failureFacts(): FactsOf =
    when (this) {
        is CancellationException -> FactsOf.NotOurs
        is FailureException -> FactsOf.Ours(failure)
        else -> FactsOf.NotOurs
    }
