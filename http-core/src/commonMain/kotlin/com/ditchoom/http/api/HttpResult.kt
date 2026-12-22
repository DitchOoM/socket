package com.ditchoom.http.api

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.RedirectChain
import com.ditchoom.http.Refused
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Status
import com.ditchoom.http.Undecodable
import com.ditchoom.http.allowed
import com.ditchoom.http.challenges
import com.ditchoom.http.location
import com.ditchoom.http.retryAfter
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.EvidenceBudget
import com.ditchoom.outcome.EvidenceLimits
import com.ditchoom.outcome.Failure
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
public sealed interface Unsuccessful

/**
 * An [Unsuccessful] case that came from a response. It keeps the response's [head] (a copy in managed memory, valid for as long
 * as you hold the result) and [content], a capped copy of the start of the response's content (64 KiB by default, settable on the
 * generated factory, the same cap as [HttpResult.Unreadable]). Both are in garbage-collected memory: nothing frees them and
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
    public class Success<out T>(
        public val value: T,
        override val status: Status,
    ) : HttpResult<T>,
        HttpAnswered

    /** A 3xx status: the client did not move on. */
    public sealed interface Redirection :
        HttpResult<Nothing>,
        HttpFailed {
        /** 304: the copy you hold is current. No move. */
        @Value
        public class NotModified(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : Redirection

        /** A move the client did not follow (following is the default; this appears when that is off, or the limit was reached). */
        @Value
        public class NotFollowed(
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

            // Not the location: it may hold a token, and a result is logged.
            override fun toString(): String = "NotFollowed(status=$status, why=$why, content=$content)"
        }

        /** Any other 3xx: 300, or a move with no `Location`. */
        @Value
        public class Other(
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
        public class BadRequest(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 401. */
        @Value
        public class Unauthorized(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** The `WWW-Authenticate` challenges, one text per field. Read from [head]. */
            public val challenges: List<String> get() = head.challenges()
        }

        /** 402. */
        @Value
        public class PaymentRequired(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 403. */
        @Value
        public class Forbidden(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 404. */
        @Value
        public class NotFound(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 405. */
        @Value
        public class MethodNotAllowed(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError {
            /** The methods the resource allows (its `Allow` field); empty when it did not say. Read from [head]. */
            public val allowed: List<Method> get() = head.allowed()
        }

        /** 406. */
        @Value
        public class NotAcceptable(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 407. */
        @Value
        public class ProxyAuthenticationRequired(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 408. */
        @Value
        public class RequestTimeout(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 409. */
        @Value
        public class Conflict(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 410. */
        @Value
        public class Gone(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 411. */
        @Value
        public class LengthRequired(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 412. */
        @Value
        public class PreconditionFailed(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 413. */
        @Value
        public class ContentTooLarge(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 414. */
        @Value
        public class UriTooLong(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 415. */
        @Value
        public class UnsupportedMediaType(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 416. */
        @Value
        public class RangeNotSatisfiable(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 417. */
        @Value
        public class ExpectationFailed(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 421. */
        @Value
        public class MisdirectedRequest(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 422. */
        @Value
        public class UnprocessableContent(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 425. */
        @Value
        public class TooEarly(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 426. */
        @Value
        public class UpgradeRequired(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 428. */
        @Value
        public class PreconditionRequired(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 429. */
        @Value
        public class TooManyRequests(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 431. */
        @Value
        public class RequestHeaderFieldsTooLarge(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** 451. */
        @Value
        public class UnavailableForLegalReasons(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ClientError

        /** A 4xx status that has no case of its own (`499`, or a code registered later). */
        @Value
        public class Other(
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
        public class InternalServerError(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError

        /** 501. */
        @Value
        public class NotImplemented(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError

        /** 502. */
        @Value
        public class BadGateway(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError

        /** 503. */
        @Value
        public class ServiceUnavailable(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError

        /** 504. */
        @Value
        public class GatewayTimeout(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError

        /** 505. */
        @Value
        public class HttpVersionNotSupported(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError

        /** 511. */
        @Value
        public class NetworkAuthenticationRequired(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError

        /** A 5xx status that has no case of its own. */
        @Value
        public class Other(
            override val head: ResponseHead,
            override val content: Evidence,
        ) : ServerError
    }

    /**
     * The server answered, and its content does not decode. [why] is the decoder's failure with a copy of the start of the
     * content (64 KiB by default, see [of]); `toString` names the status, the cause's type and the size, never content.
     */
    public class Unreadable(
        override val head: ResponseHead,
        public val why: Undecodable,
    ) : HttpResult<Nothing>,
        HttpFailed {
        override val content: Evidence get() = why.evidence

        override fun equals(other: Any?): Boolean = other is Unreadable && other.head == head && other.why == why

        override fun hashCode(): Int = head.hashCode() * 31 + why.hashCode()

        override fun toString(): String = "HttpResult.Unreadable(status=$status, why=${why.cause::class.simpleName}, content=$content)"

        public companion object {
            /** What [of] keeps by default: 64 KiB. */
            public const val DEFAULT_CAP_BYTES: Int = 64 * 1_024

            /**
             * An [Unreadable] with an owned copy, in managed memory, of the first `min(available, capBytes)` bytes the content had
             * ([byteAt] reads byte `i`). [Evidence.originalSize] says how big the content was. Made only for a failed call; the
             * bytes are copied once. A negative [capBytes] keeps nothing.
             */
            public inline fun of(
                head: ResponseHead,
                cause: Throwable,
                originalSize: Long,
                available: Int,
                capBytes: Int = DEFAULT_CAP_BYTES,
                byteAt: (Int) -> Byte,
            ): Unreadable {
                val cap = if (capBytes < 0) 0 else capBytes
                val budget = EvidenceBudget(EvidenceLimits.Default.withPerFailureBytes(cap).withTotalBytes(cap.toLong()))
                val kept = budget.capture(originalSize, available, byteAt).copy()
                budget.close()
                return Unreadable(head, Undecodable(cause, kept))
            }
        }
    }

    /**
     * A 2xx whose content ended early: the answer's [head] came, and [received] bytes of its content, then the exchange ended for
     * [why] (the peer reset it, the link broke). The caller knows the status and how far it got (resume with a Range request). A status
     * that is no success whose content is cut is its own case ([HttpFailed], with truncated evidence), not this.
     */
    @Value
    public class Incomplete(
        public val head: ResponseHead,
        public val why: End,
        public val received: ByteCount,
    ) : HttpResult<Nothing>,
        HttpAnswered,
        Unsuccessful {
        override val status: Status get() = head.status
    }

    /** The request never left (nothing was written, or the peer said it did not act on it): sending it again is safe. */
    @Value
    public class NotSent(
        public val why: Failure,
    ) : HttpResult<Nothing>,
        Unsuccessful

    /** The request left and no usable response came; the server may have acted on it. */
    @Value
    public class NoResponse(
        public val why: Failure,
    ) : HttpResult<Nothing>,
        Unsuccessful

    public companion object {
        /** A success with [value], answered with [status] (a 2xx). For a fake in a test, or an answer an interceptor makes. */
        public fun <T> success(
            value: T,
            status: Status = Status.Ok,
        ): HttpResult<T> =
            if (status.code in
                200..299
            ) {
                Success(value, status)
            } else {
                of(ResponseHead(status, HttpVersion.Http11, Fields.Empty), Evidence.None) { value }
            }

        /** The failed answer for [head] and [content]; a 2xx head is no failure and gives [NoResponse]. */
        public fun answered(
            head: ResponseHead,
            content: Evidence = Evidence.None,
        ): HttpResult<Nothing> = unsuccessful(head, content)

        /** As [answered], for a call that went through [chain]: what a [Redirection.NotFollowed] says of the way and of why it stopped. */
        public fun answered(
            head: ResponseHead,
            content: Evidence,
            chain: RedirectChain,
        ): HttpResult<Nothing> =
            when (val result = unsuccessful(head, content)) {
                is Redirection.NotFollowed -> Redirection.NotFollowed(result.head, result.content, result.location, chain)
                else -> result
            }

        /** [Unreadable] for [head], with [why] holding the content that did not decode. */
        public fun unreadable(
            head: ResponseHead,
            why: Undecodable,
        ): HttpResult<Nothing> = Unreadable(head, why)

        /** [NotSent] for [why]. */
        public fun notSent(why: Failure): HttpResult<Nothing> = NotSent(why)

        /** [NoResponse] for [why]. */
        public fun noResponse(why: Failure): HttpResult<Nothing> = NoResponse(why)

        /**
         * The result for a response with [head]: [value] is called only for a 2xx, to make the content; any other status is the case
         * that names it, holding [head] and [content]. A 1xx is never a final answer: it is a [NoResponse] whose [why] is [Refused].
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
                else -> NoResponse(Refused(head.status, content))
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
    }
}

/**
 * What one live channel (server-sent events, a bidirectional stream) came to. Never thrown. A status the call's error type does
 * not declare is always [NotOpened]; a call with no error type is a `ChannelResult<R, Nothing>`.
 */
@ExperimentalHttpApi
public sealed interface ChannelResult<out R, out E> {
    /** The channel opened and ended; [value] is what the caller's block returned. */
    @Value
    public class Closed<out R>(
        public val value: R,
    ) : ChannelResult<R, Nothing>

    /** The server refused to open it with a status the call's error type declares. */
    @Value
    public class Rejected<out E>(
        public val head: ResponseHead,
        public val error: E,
    ) : ChannelResult<Nothing, E>

    /** The channel never opened, for [why]. */
    @Value
    public class NotOpened(
        public val why: Failure,
    ) : ChannelResult<Nothing, Nothing>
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
