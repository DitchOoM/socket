package com.ditchoom.http

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.sansio.End
import com.ditchoom.sansio.FailureKind
import com.ditchoom.sansio.Limit
import kotlin.time.Duration

/**
 * Why an HTTP call did not happen, as what the caller may do next. Each leaf is one of sans-io's three groups, so generic
 * code (retry, breakers, metrics) branches on [com.ditchoom.sansio.Failure.Unavailable] /
 * [com.ditchoom.sansio.Failure.Closed] / [com.ditchoom.sansio.Failure.Rejected] and HTTP code on these leaves. A response with any status is a response, never a
 * failure.
 */
@ExperimentalHttpApi
public sealed interface HttpFailure {
    public val kind: FailureKind

    /**
     * The server answered with [status], which the call does not take as its answer; [content] is the response's body,
     * owned by this failure (empty when there was none). Decode it on demand with the codec the API's error type uses.
     * A leaf of [Unavailable] for the statuses that ask to try later, of [Rejected] for the rest.
     */
    public sealed interface Answered : HttpFailure {
        public val status: Status
        public val content: ReadBuffer
    }

    /** Nothing is wrong with the request: the same call can succeed later. */
    public sealed interface Unavailable :
        HttpFailure,
        com.ditchoom.sansio.Failure.Unavailable {
        /**
         * The peer said it did not act on the request (HTTP/2 or HTTP/3 GOAWAY past it, REFUSED_STREAM, or an HTTP/1.1
         * connection that closed before any response byte to a reused connection's request). Safe to send again,
         * whatever the method.
         */
        public object NotProcessed : Unavailable {
            override val kind: FailureKind get() = FailureKind.NotProcessed

            override fun toString(): String = "HttpFailure.Unavailable.NotProcessed"
        }

        /**
         * No connection was made for it: the dial ended with [end] (connection refused, no route, DNS, a timeout while
         * dialling) before anything was sent. Safe to send again, as the client's retry rules decide.
         */
        public class NotConnected(
            public val end: End<*>,
        ) : Unavailable {
            override val kind: FailureKind
                get() = if (end is End.Failed<*>) end.kind else FailureKind.Unreachable

            override fun toString(): String = "HttpFailure.Unavailable.NotConnected($end)"
        }

        /** No connection or stream had room for it now (pool, concurrent-stream limit). */
        public object Busy : Unavailable {
            override val kind: FailureKind get() = FailureKind.Busy

            override fun toString(): String = "HttpFailure.Unavailable.Busy"
        }

        /**
         * The connection ended with [end] after the request began to go out and before the response was whole, during
         * [phase], on a connection that was [use]. The server may have acted on it: only a replay-safe call is sent
         * again by itself.
         */
        public class Interrupted(
            public val end: End<*>,
            public val phase: Phase,
            public val use: ConnectionUse,
        ) : Unavailable {
            override val kind: FailureKind
                get() =
                    when (end) {
                        is End.Failed<*> -> end.kind
                        else -> FailureKind.Lost
                    }

            override fun toString(): String = "HttpFailure.Unavailable.Interrupted($end, $phase, $use)"
        }

        /**
         * An interceptor declined the call for [kind] (a retry budget spent, a circuit open): generic code's answer in
         * HTTP's type (`Attempt.failure`).
         */
        public class Declined(
            override val kind: FailureKind,
        ) : Unavailable {
            override fun toString(): String = "HttpFailure.Unavailable.Declined($kind)"
        }

        /** The server answered [status], one that asks to try later (408, 425, 429, 502, 503, 504; [Status.asksLater]). */
        public class Later(
            override val status: Status,
            override val content: ReadBuffer,
        ) : Unavailable,
            Answered {
            override val kind: FailureKind get() = status.kind

            override fun toString(): String = "HttpFailure.Unavailable.Later($status, ${content.remaining()} bytes)"
        }
    }

    /** The connection the call was made on is over, as [end] says: the same call needs a new connection. */
    public sealed interface Closed :
        HttpFailure,
        com.ditchoom.sansio.Failure.Closed {
        /** The connection ended before the exchange finished. Repeat only a method that [Method.isIdempotent]. */
        public class Ended(
            override val end: End<*>,
        ) : Closed {
            override val kind: FailureKind get() = FailureKind.Ended

            override fun toString(): String = "HttpFailure.Closed.Ended($end)"
        }
    }

    /** The request cannot succeed as asked: do not repeat it unchanged. */
    public sealed interface Rejected :
        HttpFailure,
        com.ditchoom.sansio.Failure.Rejected {
        /**
         * The server's certificate was not trusted: the dial ended with [end] (its detail names the chain's fault, as
         * `ChainNotVerified` does). The same call fails the same way until the trust configuration changes; never retried.
         */
        public class Untrusted(
            public val end: End<*>,
        ) : Rejected {
            override val kind: FailureKind get() = FailureKind.Untrusted

            override fun toString(): String = "HttpFailure.Rejected.Untrusted($end)"
        }

        /** The request's head is larger than [which] allows: [asked] where [allowed] is the bound. */
        public class HeadTooLarge(
            public val which: Limit,
            public val asked: Long,
            public val allowed: Long,
        ) : Rejected {
            override val kind: FailureKind get() = FailureKind.LimitExceeded

            override fun toString(): String = "HttpFailure.Rejected.HeadTooLarge($which, asked=$asked, allowed=$allowed)"
        }

        /** The server answered [status], neither a success nor one that asks to try later. */
        public class Refused(
            override val status: Status,
            override val content: ReadBuffer,
        ) : Rejected,
            Answered {
            override val kind: FailureKind get() = status.kind

            override fun toString(): String = "HttpFailure.Rejected.Refused($status, ${content.remaining()} bytes)"
        }

        /** The response's content could not be decoded into the call's type: [cause] is what its codec threw. */
        public class Undecodable(
            public val cause: Throwable,
        ) : Rejected {
            override val kind: FailureKind get() = FailureKind.Codec

            override fun toString(): String = "HttpFailure.Rejected.Undecodable($cause)"
        }

        /** The response's content passed [allowed] bytes, the most the call holds. */
        public class ContentTooLarge(
            public val allowed: Long,
        ) : Rejected {
            override val kind: FailureKind get() = FailureKind.LimitExceeded

            override fun toString(): String = "HttpFailure.Rejected.ContentTooLarge(allowed=$allowed)"
        }

        /** The connection's version cannot carry the request (a trailer to an HTTP/1.0 peer, CONNECT-UDP over HTTP/1.1). */
        public class Unsupported(
            public val version: HttpVersion,
        ) : Rejected {
            override val kind: FailureKind get() = FailureKind.Codec

            override fun toString(): String = "HttpFailure.Rejected.Unsupported($version)"
        }
    }
}

/** Where an exchange was when its connection ended. Spec-closed. */
@ExperimentalHttpApi
public enum class Phase {
    /** No complete response head had arrived. */
    ResponseHead,

    /** The head had arrived; the content was cut. */
    ResponseBody,
}

/** Whether an exchange ran on a connection dialled for it or on one kept from an earlier exchange. */
@ExperimentalHttpApi
public sealed interface ConnectionUse {
    /** Dialled for this exchange. */
    public object Fresh : ConnectionUse {
        override fun toString(): String = "ConnectionUse.Fresh"
    }

    /** Kept idle for [idleFor] since its previous exchange. */
    public class Reused(
        public val idleFor: Duration,
    ) : ConnectionUse {
        override fun toString(): String = "ConnectionUse.Reused($idleFor)"
    }
}
