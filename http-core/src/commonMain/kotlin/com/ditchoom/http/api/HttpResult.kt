@file:MustUseReturnValues

package com.ditchoom.http.api

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.AnsweredNo
import com.ditchoom.http.ContentUnreadable
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.RedirectChain
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.ResponseLost
import com.ditchoom.http.ResponseTooLarge
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Status
import com.ditchoom.http.Undecodable
import com.ditchoom.http.allowed
import com.ditchoom.http.challenges
import com.ditchoom.http.failureKind
import com.ditchoom.http.location
import com.ditchoom.http.retryAfter
import com.ditchoom.http.wait
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Fields

/** A case of a result that came from a response: the server answered, with [status]. */
@ExperimentalHttpApi
public sealed interface HttpAnswered {
    /** What the server answered. */
    public val status: Status
}

/**
 * Every case of a result that is not the success the call asked for: a status that is no success, content that does not
 * decode, a request that never left, a request with no usable response. `orReturn` hands one of these to its block, and a `when`
 * over it is exhaustive.
 */
@ExperimentalHttpApi
public sealed interface Unsuccessful {
    /**
     * What to do about it, and what to say, in the words of every failure of the library. It does not say whether the server may have acted on
     * the request: the case does ([HttpResult.NotSent] means no, [HttpResult.NoResponse] and an answer mean perhaps).
     */
    public val kind: FailureKind
}

/**
 * An [Unsuccessful] case that came from a response. It keeps the response's [head] (a copy in managed memory, valid for as long
 * as you hold the result) and [content], a capped copy of the start of the response's content (64 KiB by default,
 * `HttpSettings.evidence`). Both are in garbage-collected memory: nothing frees them and
 * nothing of the client's buffers is held. Made only for a failed call: a success keeps neither. Cases are equal when their head
 * (status, version, fields) and content bytes are equal.
 */
@ExperimentalHttpApi
public sealed interface HttpFailed :
    HttpAnswered,
    Unsuccessful {
    public val head: ResponseHead

    /** The start of the response's content, as far as the cap keeps it; [Evidence.originalSize] says how much there was. */
    public val content: Evidence

    override val status: Status get() = head.status

    /** When the response said to ask again (`Retry-After`); [RetryHint.Unstated] when it did not say. Read from [head]. */
    public val retryAfter: RetryHint get() = head.retryAfter()

    /** What the [status] says, with [retryAfter]. */
    override val kind: FailureKind get() = status.failureKind(retryAfter)
}

/**
 * What one HTTP call came to, from the coarse group down to the exact status. Branch on the group, or on the case when
 * it matters; every case that came from a response is an [HttpAnswered] and has its `status`. A call that has its own error
 * type returns [HttpResultOr], which is this plus [HttpResultOr.Refused].
 *
 * Never thrown. A success is one small object holding its value and its status. The named statuses of [ClientError] and
 * [ServerError] are a fixed list: a status registered later stays [ClientError.Other] or [ServerError.Other], so that no
 * `when` of yours changes meaning. Build one with the factories of the companion (a fake in a test, an interceptor's answer).
 */
@ExperimentalHttpApi
public sealed interface HttpResult<out T> : HttpResultOr<T, Nothing> {
    /** A 2xx status, and its content. */
    @Value
    public class Success<out T>
        @InternalHttpApi
        constructor(
            public val value: T,
            override val status: Status,
        ) : HttpResult<T>,
            HttpAnswered

    /** A 3xx status: the client did not move on. */
    public sealed interface Redirection :
        HttpResult<Nothing>,
        HttpFailed {
        /** 304: the copy you hold is current. No move, and nothing failed: its [kind] is `Declined` only because no new content came. */
        @Value
        public class NotModified internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : Redirection {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(304, fields), content)
        }

        /** A move the client did not follow (following is the default; this appears when that is off, or the limit was reached). */
        @Value
        public class NotFollowed internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
            /** Where the server sent the call. */
            public val location: String,
            /** The redirects followed before this one, and why this one was not ([RedirectChain.Stopped]); [RedirectChain.None] for a call that followed nothing. */
            public val chain: RedirectChain,
        ) : Redirection {
            /** Why it was not followed: turned off, a limit, a loop, a refused `Location`, `https` to `http`... */
            public val why: com.ditchoom.http.NotFollowed
                get() =
                    when (chain) {
                        is RedirectChain.Stopped -> chain.why
                        RedirectChain.None, is RedirectChain.Followed -> com.ditchoom.http.NotFollowed.TurnedOff
                    }

            override val kind: FailureKind
                get() =
                    when (val why = why) {
                        com.ditchoom.http.NotFollowed.TurnedOff, com.ditchoom.http.NotFollowed.NotAutomatic -> FailureKind.declined
                        com.ditchoom.http.NotFollowed.ToCleartext -> FailureKind.notSecure
                        com.ditchoom.http.NotFollowed.RetryAfterTooLong -> FailureKind.busy(retryAfter.wait)
                        com.ditchoom.http.NotFollowed.ContentNotRepeatable -> FailureKind.wrongCall
                        com.ditchoom.http.NotFollowed.NoUsableLocation, com.ditchoom.http.NotFollowed.LocationRefused,
                        com.ditchoom.http.NotFollowed.Loop, is com.ditchoom.http.NotFollowed.LimitReached,
                        -> FailureKind.peerBroken
                    }

            // Not the location: it may hold a token, and a result is logged.
            override fun toString(): String = "NotFollowed(status=$status, why=$why, content=$content)"
        }

        /** Any other 3xx: 300, or a move with no `Location`. */
        @Value
        public class Other internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : Redirection
    }

    /** A 4xx status: one case for each registered code, and [Other] for the rest. The list is fixed. */
    public sealed interface ClientError :
        HttpResult<Nothing>,
        HttpFailed {
        /** 400. */
        @Value
        public class BadRequest internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(400, fields), content)
        }

        /** 401. */
        @Value
        public class Unauthorized internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(401, fields), content)

            /** The `WWW-Authenticate` challenges, one text per field. Read from [head]. */
            public val challenges: List<String> get() = head.challenges()
        }

        /** 402. */
        @Value
        public class PaymentRequired internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(402, fields), content)
        }

        /** 403. */
        @Value
        public class Forbidden internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(403, fields), content)
        }

        /** 404. */
        @Value
        public class NotFound internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(404, fields), content)
        }

        /** 405. */
        @Value
        public class MethodNotAllowed internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(405, fields), content)

            /** The methods the resource allows (its `Allow` field); empty when it did not say. Read from [head]. */
            public val allowed: List<Method> get() = head.allowed()
        }

        /** 406. */
        @Value
        public class NotAcceptable internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(406, fields), content)
        }

        /** 407. */
        @Value
        public class ProxyAuthenticationRequired internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(407, fields), content)
        }

        /** 408. */
        @Value
        public class RequestTimeout internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(408, fields), content)
        }

        /** 409. */
        @Value
        public class Conflict internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(409, fields), content)
        }

        /** 410. */
        @Value
        public class Gone internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(410, fields), content)
        }

        /** 411. */
        @Value
        public class LengthRequired internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(411, fields), content)
        }

        /** 412. */
        @Value
        public class PreconditionFailed internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(412, fields), content)
        }

        /** 413. */
        @Value
        public class ContentTooLarge internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(413, fields), content)
        }

        /** 414. */
        @Value
        public class UriTooLong internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(414, fields), content)
        }

        /** 415. */
        @Value
        public class UnsupportedMediaType internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(415, fields), content)
        }

        /** 416. */
        @Value
        public class RangeNotSatisfiable internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(416, fields), content)
        }

        /** 417. */
        @Value
        public class ExpectationFailed internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(417, fields), content)
        }

        /** 421. */
        @Value
        public class MisdirectedRequest internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(421, fields), content)
        }

        /** 422. */
        @Value
        public class UnprocessableContent internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(422, fields), content)
        }

        /** 425. */
        @Value
        public class TooEarly internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(425, fields), content)
        }

        /** 426. */
        @Value
        public class UpgradeRequired internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(426, fields), content)
        }

        /** 428. */
        @Value
        public class PreconditionRequired internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(428, fields), content)
        }

        /** 429. */
        @Value
        public class TooManyRequests internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(429, fields), content)
        }

        /** 431. */
        @Value
        public class RequestHeaderFieldsTooLarge internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(431, fields), content)
        }

        /** 451. */
        @Value
        public class UnavailableForLegalReasons internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(451, fields), content)
        }

        /** A 4xx status that has no case of its own (`499`, or a code registered later). */
        @Value
        public class Other internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError
    }

    /** A 5xx status: one case for each registered code, and [Other] for the rest. The list is fixed. */
    public sealed interface ServerError :
        HttpResult<Nothing>,
        HttpFailed {
        /** 500. */
        @Value
        public class InternalServerError internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(500, fields), content)
        }

        /** 501. */
        @Value
        public class NotImplemented internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(501, fields), content)
        }

        /** 502. */
        @Value
        public class BadGateway internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(502, fields), content)
        }

        /** 503. */
        @Value
        public class ServiceUnavailable internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(503, fields), content)
        }

        /** 504. */
        @Value
        public class GatewayTimeout internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(504, fields), content)
        }

        /** 505. */
        @Value
        public class HttpVersionNotSupported internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(505, fields), content)
        }

        /**
         * 507: the server has no room to keep what the request stored (a full disk or quota). Its `kind` is `NeedsUser(FreeSpace)`: make room
         * there, then try again. It is the server's storage that is full, not a limit of the request, so the same call can work later.
         */
        @Value
        public class InsufficientStorage internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(507, fields), content)
        }

        /** 511. */
        @Value
        public class NetworkAuthenticationRequired internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError {
            /** This answer as an app's test makes it: its status is the case's own. */
            public constructor(fields: Fields = Fields.Empty, content: Evidence = Evidence.None) : this(answer(511, fields), content)
        }

        /** A 5xx status that has no case of its own. */
        @Value
        public class Other internal constructor(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError
    }

    /**
     * The server answered, and its content cannot be the call's value: [why] says whether a decoder refused it ([Undecodable]) or there was
     * more of it than the client holds for a decoder ([ResponseTooLarge]). [content] is a copy of its start (64 KiB by default,
     * `HttpSettings.evidence`); `toString` names the status, the cause's type and the size, never content.
     */
    @Value
    public class Unreadable internal constructor(
        override val head: ResponseHead,
        public val why: ContentUnreadable,
    ) : HttpResult<Nothing>,
        HttpFailed {
        override val content: Evidence get() = why.evidence

        /** [why]'s: the status was a success. */
        override val kind: FailureKind get() = why.kind
    }

    /**
     * A 2xx whose content ended early: the answer's [head] came, and [received] bytes of its content (unpacked ones, when the client
     * unpacks it), then the exchange ended for [why] (the peer reset it, the link broke, the packed content is damaged). The caller
     * knows the status and how far it got (resume with a Range request). A status that is no success whose content is cut is its own
     * case ([HttpFailed], with truncated evidence), not this.
     */
    @Value
    public class Incomplete
        @InternalHttpApi
        constructor(
            public val head: ResponseHead,
            public val why: End,
            public val received: ByteCount,
        ) : HttpResult<Nothing>,
            HttpAnswered,
            Unsuccessful {
            override val status: Status get() = head.status

            /** [why]'s. */
            override val kind: FailureKind get() = why.kind
        }

    /**
     * The request never left (nothing was written, or the peer said it did not act on it): sending it again is safe, whatever the method.
     * Whether it is any use is `kind.retry`: a text that is no URL, a client that was shut down or a refused address stay what they are.
     */
    @Value
    public class NotSent internal constructor(
        public val why: RequestNotSent,
    ) : HttpResult<Nothing>,
        Unsuccessful {
        /** [why]'s. */
        override val kind: FailureKind get() = why.kind
    }

    /** The request left and no usable response came; the server may have acted on it, so sending it again may do it twice. */
    @Value
    public class NoResponse internal constructor(
        public val why: ResponseLost,
    ) : HttpResult<Nothing>,
        Unsuccessful {
        /** [why]'s. It does not say that sending it again is safe: that is the request's to say. */
        override val kind: FailureKind get() = why.kind
    }

    public companion object {
        /** A success with [value], answered with [status]. For a fake in a test, or an answer an interceptor makes. */
        public fun <T> success(
            value: T,
            status: SuccessStatus = SuccessStatus.Ok,
        ): HttpResult<T> = Success(value, status.status)

        /** [Incomplete]: a 2xx whose content ended after [received] bytes for [why]. */
        public fun incomplete(
            why: End,
            received: ByteCount,
            status: SuccessStatus = SuccessStatus.Ok,
            fields: Fields = Fields.Empty,
        ): HttpResult<Nothing> = Incomplete(answer(status.status.code, fields), why, received)

        /** The failed answer for [head] and [content] of a call that went through [chain]: what a [Redirection.NotFollowed] says of the way and of why it stopped. */
        @InternalHttpApi
        public fun answered(
            head: ResponseHead,
            content: Evidence,
            chain: RedirectChain,
        ): HttpResult<Nothing> =
            when (val result = unsuccessful(head, content)) {
                is Redirection.NotFollowed -> Redirection.NotFollowed(result.head, result.content, result.location, chain)
                else -> result
            }

        /** [Unreadable] for [head], with [why] holding the start of the content. */
        public fun unreadable(
            head: ResponseHead,
            why: ContentUnreadable,
        ): HttpResult<Nothing> = Unreadable(head, why)

        /** [NotSent] for [why]. */
        public fun notSent(why: RequestNotSent): HttpResult<Nothing> = NotSent(why)

        /** [NoResponse] for [why]. */
        public fun noResponse(why: ResponseLost): HttpResult<Nothing> = NoResponse(why)

        /**
         * The result for a response with [head]: [value] is called only for a 2xx, to make the content; any other status is the case
         * that names it, holding [head] and [content]. A 1xx is never a final answer: it is a [NoResponse] whose [why] is [AnsweredNo].
         */
        public inline fun <T> of(
            head: ResponseHead,
            content: Evidence,
            value: () -> T,
        ): HttpResult<T> = if (head.status.code in 200..299) Success(value(), head.status) else unsuccessful(head, content)

        /** The result for a response with a status that is not a 2xx. */
        @PublishedApi
        internal fun unsuccessful(
            head: ResponseHead,
            content: Evidence,
        ): HttpResult<Nothing> =
            when (head.status.code) {
                304 -> Redirection.NotModified(head, content)
                in 300..399 -> {
                    val location = head.location()
                    if (location.isEmpty() ||
                        head.status.code == 300
                    ) {
                        Redirection.Other(head, content)
                    } else {
                        Redirection.NotFollowed(head, content, location, RedirectChain.None)
                    }
                }
                in 400..499 -> clientError(head, content)
                in 500..599 -> serverError(head, content)
                else -> NoResponse(AnsweredNo(head.status, content))
            }

        private fun clientError(
            head: ResponseHead,
            content: Evidence,
        ): ClientError =
            when (head.status.code) {
                400 -> ClientError.BadRequest(head, content)
                401 -> ClientError.Unauthorized(head, content)
                402 -> ClientError.PaymentRequired(head, content)
                403 -> ClientError.Forbidden(head, content)
                404 -> ClientError.NotFound(head, content)
                405 -> ClientError.MethodNotAllowed(head, content)
                406 -> ClientError.NotAcceptable(head, content)
                407 -> ClientError.ProxyAuthenticationRequired(head, content)
                408 -> ClientError.RequestTimeout(head, content)
                409 -> ClientError.Conflict(head, content)
                410 -> ClientError.Gone(head, content)
                411 -> ClientError.LengthRequired(head, content)
                412 -> ClientError.PreconditionFailed(head, content)
                413 -> ClientError.ContentTooLarge(head, content)
                414 -> ClientError.UriTooLong(head, content)
                415 -> ClientError.UnsupportedMediaType(head, content)
                416 -> ClientError.RangeNotSatisfiable(head, content)
                417 -> ClientError.ExpectationFailed(head, content)
                421 -> ClientError.MisdirectedRequest(head, content)
                422 -> ClientError.UnprocessableContent(head, content)
                425 -> ClientError.TooEarly(head, content)
                426 -> ClientError.UpgradeRequired(head, content)
                428 -> ClientError.PreconditionRequired(head, content)
                429 -> ClientError.TooManyRequests(head, content)
                431 -> ClientError.RequestHeaderFieldsTooLarge(head, content)
                451 -> ClientError.UnavailableForLegalReasons(head, content)
                else -> ClientError.Other(head, content)
            }

        private fun serverError(
            head: ResponseHead,
            content: Evidence,
        ): ServerError =
            when (head.status.code) {
                500 -> ServerError.InternalServerError(head, content)
                501 -> ServerError.NotImplemented(head, content)
                502 -> ServerError.BadGateway(head, content)
                503 -> ServerError.ServiceUnavailable(head, content)
                504 -> ServerError.GatewayTimeout(head, content)
                505 -> ServerError.HttpVersionNotSupported(head, content)
                507 -> ServerError.InsufficientStorage(head, content)
                511 -> ServerError.NetworkAuthenticationRequired(head, content)
                else -> ServerError.Other(head, content)
            }
    }
}

/** A success together with the head of the response that carried it: ask for it in the return type, `HttpResult<WithHead<Room>>`. */
@ExperimentalHttpApi
@Value
public class WithHead<out T>(
    /** The response's head, a copy in managed memory. */
    public val head: ResponseHead,
    public val value: T,
)

/**
 * [HttpResult] for a call with its own error type [E]: the cases of [HttpResult] plus [Refused], for a status [E] declares
 * (`@StatusCode`). A `when` over the result names [HttpResult]'s cases and [Refused].
 */
@ExperimentalHttpApi
public sealed interface HttpResultOr<out T, out E> {
    /** The server answered a status the call's error type declares; [error] is its case, [head] the response's head. */
    @Value
    public class Refused<out E>(
        public val head: ResponseHead,
        public val error: E,
    ) : HttpResultOr<Nothing, E>,
        HttpAnswered,
        Unsuccessful {
        override val status: Status get() = head.status

        /** What the [status] says, with the answer's `Retry-After`. [error] says what it means to your service. */
        override val kind: FailureKind get() = status.failureKind(head.retryAfter())
    }
}

/**
 * The value of a success, or [onFail] with the [Unsuccessful] case, which must end the caller (return, throw). A `when` over
 * the argument of [onFail] is exhaustive.
 */
@ExperimentalHttpApi
public inline fun <T, E> HttpResultOr<T, E>.orReturn(onFail: (Unsuccessful) -> Nothing): T =
    when (this) {
        is HttpResult.Success -> value
        is HttpResultOr.Refused -> onFail(this)
        is HttpResult.Redirection -> onFail(this)
        is HttpResult.ClientError -> onFail(this)
        is HttpResult.ServerError -> onFail(this)
        is HttpResult.Unreadable -> onFail(this)
        is HttpResult.Incomplete -> onFail(this)
        is HttpResult.NotSent -> onFail(this)
        is HttpResult.NoResponse -> onFail(this)
    }

/** The head of an answer made here, not read: [code] and [fields]. */
internal fun answer(
    code: Int,
    fields: Fields,
): ResponseHead = ResponseHead(Status(code), HttpVersion.Http11, fields)
