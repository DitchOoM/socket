package com.ditchoom.http

import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LengthMismatch
import com.ditchoom.outcome.NotEncoded
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import com.ditchoom.transport.NotOpened

// What an HTTP call can fail with, by name. [HttpResult.NotSent] holds a [RequestNotSent], [HttpResult.NoResponse] a [ResponseLost]; a call that
// answers an Outcome (the redirect hops, a version's own `send`) answers a [CallFailed], which is the two together. The server side names
// [TrailersNotSent] and [InterimNotSent]. Whether a request may be sent again is read from the type: [NotProcessed] alone says that the server, or
// the protocol, guarantees that nothing was done; whatever else was after the request may have been acted on is a [ResponseLost].

/**
 * Why an HTTP call has no answer: either [RequestNotSent] or [ResponseLost]. The two are never one: a `when` that names both is exhaustive, and
 * which one it is says whether sending the request again is safe by itself.
 */
@ExperimentalHttpApi
@OptIn(ProtocolAuthor::class)
public sealed interface CallFailed : Failure

/**
 * The request did not go: nothing was written, or the peer, or the protocol, guarantees that it did nothing ([NotProcessed]). Sending it again is
 * safe, whatever the method; whether it is any use is [kind]`.retry`.
 *
 * ```text
 * RequestNotSent
 * +-- NoConnection       why: NotOpened
 * +-- NeitherConnected   HTTP/3 and TCP each: RequestNotSent
 * +-- BadCall            BadUrl, NoCodecFor, Unsupported, FieldNotAllowed, HeadTooLarge, UnreadableContentLength, ExtendedConnectNotEnabled,
 * |                      VersionNotSpoken, TlsNotPossible, ContentLength, ContentNotEncoded
 * +-- AllBusy            what: BusyKind
 * +-- NotProcessed       code: EndCode
 * +-- ClientClosed
 * \-- Intercepted        why: Failure
 * ```
 *
 * The cases of [BadCall] may grow in a later version, so a `when` that lists its cases must also name [BadCall] (or have an `else`), and the
 * compiler asks for it.
 */
@ExperimentalHttpApi
@OptIn(ProtocolAuthor::class)
public sealed interface RequestNotSent : CallFailed {
    /** No connection to the origin was made, for [why]. */
    @Value
    public class NoConnection(
        public val why: NotOpened,
    ) : RequestNotSent {
        override val kind: FailureKind get() = why.kind

        override fun equals(other: Any?): Boolean = other is NoConnection && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Failure/Http/RequestNotSent/NoConnection(why=$why)"
    }

    /** What the caller asked cannot be sent, whatever the connection: the same call fails again, so another try needs another call. */
    public sealed interface BadCall : RequestNotSent {
        override val kind: FailureKind get() = FailureKind.wrongCall

        /** The request's content was given a count that is not the declared one; nothing of it was sent. */
        @Value
        public class ContentLength(
            public val why: LengthMismatch,
        ) : BadCall {
            override fun equals(other: Any?): Boolean =
                other is ContentLength && other.why.declared == why.declared && other.why.sent == why.sent

            override fun hashCode(): Int = 31 * why.declared.hashCode() + why.sent.hashCode()

            override fun toString(): String = "Failure/Http/RequestNotSent/BadCall/ContentLength(why=$why)"
        }

        /** The request's content could not be made into bytes: the encoder threw [why]'s cause; nothing was sent. */
        @Value
        public class ContentNotEncoded(
            public val why: NotEncoded,
        ) : BadCall {
            override fun toString(): String = "Failure/Http/RequestNotSent/BadCall/ContentNotEncoded"
        }

        private class NameTheGroup private constructor() : BadCall {
            override fun toString(): String = "Failure/UnnamedBadCall"
        }
    }

    /** Every connection, or every stream of the one connection, was in use for as long as the call may wait: [what] says which. Nothing was sent. */
    @Value
    public class AllBusy(
        public val what: BusyKind,
    ) : RequestNotSent {
        override val kind: FailureKind get() = FailureKind.busy

        override fun equals(other: Any?): Boolean = other is AllBusy && other.what == what

        override fun hashCode(): Int = what.hashCode()

        override fun toString(): String = "Failure/Http/RequestNotSent/AllBusy(what=$what)"
    }

    /** The client was closed, or its owner ended, before the request went out. */
    public object ClientClosed : RequestNotSent {
        override val kind: FailureKind get() = FailureKind.stopped

        override fun toString(): String = "Failure/Http/RequestNotSent/ClientClosed"
    }

    /** An interceptor of the app ended the call with a failure of its own, [why], before the request went out. [kind] is [why]'s. */
    @Value
    public class Intercepted(
        public val why: Failure,
    ) : RequestNotSent {
        override val kind: FailureKind get() = why.kind

        override fun equals(other: Any?): Boolean = other is Intercepted && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Failure/Http/RequestNotSent/Intercepted(why=$why)"
    }
}

/**
 * The request left, or may have, and no answer came that is a response: the server may have acted on it, so sending it again may do it twice. Only
 * the request knows whether that is safe (its method, an idempotency key).
 *
 * ```text
 * ResponseLost
 * +-- NoAnswer           Silent, WaitPassed
 * +-- TurnedAway         AnsweredLater, AnsweredNo
 * +-- ConnectionEnded    end: End
 * +-- NextNotSent        why: RequestNotSent
 * +-- NotUnderstood      HeadTooLarge, ResponseTooLarge, Corrupt, WrongFormat, TooManyInterimHeads, UnreadableContentLength,
 * |                      StatusNotAllowedHere
 * \-- Intercepted        why: Failure
 * ```
 *
 * The cases inside [NoAnswer], [TurnedAway] and [NotUnderstood] may grow in a later version, so a `when` that lists cases must also name the
 * group (or have an `else`), and the compiler asks for it.
 */
@ExperimentalHttpApi
@OptIn(ProtocolAuthor::class)
public sealed interface ResponseLost : CallFailed {
    /** The server said nothing for as long as the call waits. */
    public sealed interface NoAnswer : ResponseLost {
        /** The wait for the response's head that the call's read policy allows passed. */
        @Value
        public class WaitPassed(
            public val passed: DeadlinePassed,
        ) : NoAnswer {
            override val kind: FailureKind get() = passed.kind

            override fun equals(other: Any?): Boolean = other is WaitPassed && other.passed.bytesTaken == passed.bytesTaken

            override fun hashCode(): Int = passed.bytesTaken.hashCode()

            override fun toString(): String = "Failure/Http/ResponseLost/NoAnswer/WaitPassed(passed=$passed)"
        }

        private class NameTheGroup private constructor() : NoAnswer {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedNoAnswer"
        }
    }

    /** The server answered with a status that is no success and no answer the call can use: a 1xx that is no final head, or a failed answer an interceptor turned into a failure. */
    public sealed interface TurnedAway : ResponseLost {
        private class NameTheGroup private constructor() : TurnedAway {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedTurnedAway"
        }
    }

    /** The connection, or the stream, ended with [end] before a response came. */
    @Value
    public class ConnectionEnded(
        public val end: End,
    ) : ResponseLost {
        override val kind: FailureKind get() = end.kind

        override fun equals(other: Any?): Boolean = other is ConnectionEnded && other.end == end

        override fun hashCode(): Int = end.hashCode()

        override fun toString(): String = "Failure/Http/ResponseLost/ConnectionEnded(end=$end)"
    }

    /**
     * A request of this call was answered and asked for another one (a redirect), or was sent and is tried again, and that next request did not go, for
     * [why]: no connection to the new address, for example. The first one may have been acted on, so the call as a whole is no [RequestNotSent].
     */
    @Value
    public class NextNotSent(
        public val why: RequestNotSent,
    ) : ResponseLost {
        override val kind: FailureKind get() = why.kind

        override fun equals(other: Any?): Boolean = other is NextNotSent && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Failure/Http/ResponseLost/NextNotSent(why=$why)"
    }

    /** The response came and is not one this client can read: the peer broke a rule of HTTP, or sent more than the client holds. */
    public sealed interface NotUnderstood : ResponseLost {
        private class NameTheGroup private constructor() : NotUnderstood {
            override val kind: FailureKind get() = FailureKind.unexpected

            override fun toString(): String = "Failure/UnnamedNotUnderstood"
        }
    }

    /** An interceptor of the app ended the call with a failure of its own, [why], after the request left. [kind] is [why]'s. */
    @Value
    public class Intercepted(
        public val why: Failure,
    ) : ResponseLost {
        override val kind: FailureKind get() = why.kind

        override fun equals(other: Any?): Boolean = other is Intercepted && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Failure/Http/ResponseLost/Intercepted(why=$why)"
    }
}

/**
 * Why a response's trailing field section did not go (`closeWrite(trailers)`): a field that no trailer may be ([FieldNotAllowed]), a version that has
 * no trailers for this message ([Unsupported]), the stream [End]ed first ([Ended]) or the wait passed ([WaitPassed]). Nothing of the trailers was sent.
 * A request body's and a response body's `closeWrite(trailers)` answer the same type.
 */
@ExperimentalHttpApi
@OptIn(ProtocolAuthor::class)
public sealed interface TrailersNotSent : Failure {
    /** The stream, or the connection, ended with [end] before the trailers went. */
    @Value
    public class Ended(
        public val end: End,
    ) : TrailersNotSent {
        override val kind: FailureKind get() = end.kind

        override fun equals(other: Any?): Boolean = other is Ended && other.end == end

        override fun hashCode(): Int = end.hashCode()

        override fun toString(): String = "Failure/Http/TrailersNotSent/Ended(end=$end)"
    }

    /** The wait for the connection to take the trailers passed: [passed] says how much of the write was out. */
    @Value
    public class WaitPassed(
        public val passed: DeadlinePassed,
    ) : TrailersNotSent {
        override val kind: FailureKind get() = passed.kind

        override fun equals(other: Any?): Boolean = other is WaitPassed && other.passed.bytesTaken == passed.bytesTaken

        override fun hashCode(): Int = passed.bytesTaken.hashCode()

        override fun toString(): String = "Failure/Http/TrailersNotSent/WaitPassed(passed=$passed)"
    }
}

/**
 * Why an interim head (`interim(head)`, 103 Early Hints) did not go: a status that is no interim head here ([StatusNotAllowedHere]), a field that no
 * head may carry ([FieldNotAllowed]), or the stream [End]ed ([Ended]; also when the final response began). Nothing of it was sent.
 */
@ExperimentalHttpApi
@OptIn(ProtocolAuthor::class)
public sealed interface InterimNotSent : Failure {
    /** The stream, or the connection, ended with [end] before the head went. */
    @Value
    public class Ended(
        public val end: End,
    ) : InterimNotSent {
        override val kind: FailureKind get() = end.kind

        override fun equals(other: Any?): Boolean = other is Ended && other.end == end

        override fun hashCode(): Int = end.hashCode()

        override fun toString(): String = "Failure/Http/InterimNotSent/Ended(end=$end)"
    }
}
