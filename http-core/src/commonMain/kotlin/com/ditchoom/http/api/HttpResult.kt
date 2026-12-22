package com.ditchoom.http.api

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.Refused
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Status
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.EvidenceBudget
import com.ditchoom.outcome.EvidenceLimits
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Value

/** A case of a result that came from a response: the server answered, with [status]. */
@ExperimentalHttpApi
public sealed interface HttpAnswered {
    /** What the server answered. */
    public val status: Status
}

/**
 * What one HTTP call came to, from the coarse group down to the exact status. Branch on the group, or on the case when
 * it matters; every case that came from a response is an [HttpAnswered] and has its `status`. A call that has its own error
 * type returns [HttpResultOr], which is this plus [HttpResultOr.Refused].
 *
 * Never thrown. A success is one small object holding its value; a case without fields is a single shared object, so a
 * failed call allocates only what the case carries.
 */
@ExperimentalHttpApi
public sealed interface HttpResult<out T> : HttpResultOr<T, Nothing> {
    /** A 2xx status, and its content. */
    @Value
    public class Success<out T>
        @PublishedApi
        internal constructor(
            public val value: T,
            override val status: Status,
        ) : HttpResult<T>,
            HttpAnswered

    /** A 3xx status the client did not follow (following is the default; this appears when that is off, or the limit was reached). */
    @Value
    public class Redirect internal constructor(
        override val status: Status,
    ) : HttpResult<Nothing>,
        HttpAnswered

    /** A 4xx status: one case for each registered code, and [Other] for the rest. */
    public sealed interface ClientError :
        HttpResult<Nothing>,
        HttpAnswered {
        /** 400. */
        public object BadRequest : ClientError {
            override val status: Status get() = Status.BadRequest

            override fun toString(): String = "HttpResult.ClientError.BadRequest"
        }

        /** 401. */
        public object Unauthorized : ClientError {
            override val status: Status get() = Status.Unauthorized

            override fun toString(): String = "HttpResult.ClientError.Unauthorized"
        }

        /** 402. */
        public object PaymentRequired : ClientError {
            override val status: Status get() = Status.PaymentRequired

            override fun toString(): String = "HttpResult.ClientError.PaymentRequired"
        }

        /** 403. */
        public object Forbidden : ClientError {
            override val status: Status get() = Status.Forbidden

            override fun toString(): String = "HttpResult.ClientError.Forbidden"
        }

        /** 404. */
        public object NotFound : ClientError {
            override val status: Status get() = Status.NotFound

            override fun toString(): String = "HttpResult.ClientError.NotFound"
        }

        /** 405: the methods the resource allows (its `Allow` field); empty when it did not say. */
        @Value
        public class MethodNotAllowed(
            public val allowed: List<Method>,
        ) : ClientError {
            override val status: Status get() = Status.MethodNotAllowed
        }

        /** 406. */
        public object NotAcceptable : ClientError {
            override val status: Status get() = Status.NotAcceptable

            override fun toString(): String = "HttpResult.ClientError.NotAcceptable"
        }

        /** 407. */
        public object ProxyAuthenticationRequired : ClientError {
            override val status: Status get() = Status.ProxyAuthenticationRequired

            override fun toString(): String = "HttpResult.ClientError.ProxyAuthenticationRequired"
        }

        /** 408. */
        public object RequestTimeout : ClientError {
            override val status: Status get() = Status.RequestTimeout

            override fun toString(): String = "HttpResult.ClientError.RequestTimeout"
        }

        /** 409. */
        public object Conflict : ClientError {
            override val status: Status get() = Status.Conflict

            override fun toString(): String = "HttpResult.ClientError.Conflict"
        }

        /** 410. */
        public object Gone : ClientError {
            override val status: Status get() = Status.Gone

            override fun toString(): String = "HttpResult.ClientError.Gone"
        }

        /** 411. */
        public object LengthRequired : ClientError {
            override val status: Status get() = Status.LengthRequired

            override fun toString(): String = "HttpResult.ClientError.LengthRequired"
        }

        /** 412. */
        public object PreconditionFailed : ClientError {
            override val status: Status get() = Status.PreconditionFailed

            override fun toString(): String = "HttpResult.ClientError.PreconditionFailed"
        }

        /** 413. */
        public object ContentTooLarge : ClientError {
            override val status: Status get() = Status.ContentTooLarge

            override fun toString(): String = "HttpResult.ClientError.ContentTooLarge"
        }

        /** 414. */
        public object UriTooLong : ClientError {
            override val status: Status get() = Status.UriTooLong

            override fun toString(): String = "HttpResult.ClientError.UriTooLong"
        }

        /** 415. */
        public object UnsupportedMediaType : ClientError {
            override val status: Status get() = Status.UnsupportedMediaType

            override fun toString(): String = "HttpResult.ClientError.UnsupportedMediaType"
        }

        /** 416. */
        public object RangeNotSatisfiable : ClientError {
            override val status: Status get() = Status.RangeNotSatisfiable

            override fun toString(): String = "HttpResult.ClientError.RangeNotSatisfiable"
        }

        /** 417. */
        public object ExpectationFailed : ClientError {
            override val status: Status get() = Status.ExpectationFailed

            override fun toString(): String = "HttpResult.ClientError.ExpectationFailed"
        }

        /** 421. */
        public object MisdirectedRequest : ClientError {
            override val status: Status get() = Status.MisdirectedRequest

            override fun toString(): String = "HttpResult.ClientError.MisdirectedRequest"
        }

        /** 422. */
        public object UnprocessableContent : ClientError {
            override val status: Status get() = Status.UnprocessableContent

            override fun toString(): String = "HttpResult.ClientError.UnprocessableContent"
        }

        /** 425. */
        public object TooEarly : ClientError {
            override val status: Status get() = Status.TooEarly

            override fun toString(): String = "HttpResult.ClientError.TooEarly"
        }

        /** 426. */
        public object UpgradeRequired : ClientError {
            override val status: Status get() = Status.UpgradeRequired

            override fun toString(): String = "HttpResult.ClientError.UpgradeRequired"
        }

        /** 428. */
        public object PreconditionRequired : ClientError {
            override val status: Status get() = Status.PreconditionRequired

            override fun toString(): String = "HttpResult.ClientError.PreconditionRequired"
        }

        /** 429: when to ask again (`Retry-After`). */
        @Value
        public class TooManyRequests(
            public val retryAfter: RetryHint,
        ) : ClientError {
            override val status: Status get() = Status.TooManyRequests
        }

        /** 431. */
        public object RequestHeaderFieldsTooLarge : ClientError {
            override val status: Status get() = Status.RequestHeaderFieldsTooLarge

            override fun toString(): String = "HttpResult.ClientError.RequestHeaderFieldsTooLarge"
        }

        /** 451. */
        public object UnavailableForLegalReasons : ClientError {
            override val status: Status get() = Status.UnavailableForLegalReasons

            override fun toString(): String = "HttpResult.ClientError.UnavailableForLegalReasons"
        }

        /** A 4xx status that has no case of its own (`499`, or a code registered later). */
        @Value
        public class Other internal constructor(
            override val status: Status,
        ) : ClientError
    }

    /** A 5xx status: one case for each registered code, and [Other] for the rest. */
    public sealed interface ServerError :
        HttpResult<Nothing>,
        HttpAnswered {
        /** 500. */
        public object InternalServerError : ServerError {
            override val status: Status get() = Status.InternalServerError

            override fun toString(): String = "HttpResult.ServerError.InternalServerError"
        }

        /** 501. */
        public object NotImplemented : ServerError {
            override val status: Status get() = Status.NotImplemented

            override fun toString(): String = "HttpResult.ServerError.NotImplemented"
        }

        /** 502. */
        public object BadGateway : ServerError {
            override val status: Status get() = Status.BadGateway

            override fun toString(): String = "HttpResult.ServerError.BadGateway"
        }

        /** 503: when to ask again (`Retry-After`). */
        @Value
        public class ServiceUnavailable(
            public val retryAfter: RetryHint,
        ) : ServerError {
            override val status: Status get() = Status.ServiceUnavailable
        }

        /** 504. */
        public object GatewayTimeout : ServerError {
            override val status: Status get() = Status.GatewayTimeout

            override fun toString(): String = "HttpResult.ServerError.GatewayTimeout"
        }

        /** 505. */
        public object HttpVersionNotSupported : ServerError {
            override val status: Status get() = Status.HttpVersionNotSupported

            override fun toString(): String = "HttpResult.ServerError.HttpVersionNotSupported"
        }

        /** 511. */
        public object NetworkAuthenticationRequired : ServerError {
            override val status: Status get() = Status.NetworkAuthenticationRequired

            override fun toString(): String = "HttpResult.ServerError.NetworkAuthenticationRequired"
        }

        /** A 5xx status that has no case of its own. */
        @Value
        public class Other internal constructor(
            override val status: Status,
        ) : ServerError
    }

    /**
     * The server answered [status] and its content does not decode: a 2xx, or a status its own error type declares. [why] is
     * what the decoder threw, [bytes] a copy of the start of the content (see [Unreadable.of]). `toString` names the status,
     * the type of [why] and the size of [bytes], never content.
     */
    public class Unreadable(
        override val status: Status,
        public val why: Throwable,
        public val bytes: Evidence,
    ) : HttpResult<Nothing>,
        HttpAnswered {
        override fun equals(other: Any?): Boolean =
            other is Unreadable && other.status == status && other.why == why && other.bytes == bytes

        override fun hashCode(): Int = (status.hashCode() * 31 + why.hashCode()) * 31 + bytes.hashCode()

        override fun toString(): String = "HttpResult.Unreadable(status=$status, why=${why::class.simpleName}, bytes=$bytes)"

        public companion object {
            /** What [of] keeps by default: 64 KiB. */
            public const val DEFAULT_CAP_BYTES: Int = 64 * 1_024

            /**
             * An [Unreadable] with a copy in managed memory of the first `min(available, capBytes)` bytes the content had ([byteAt] reads
             * byte `i`). The copy is owned: it stays valid after the buffer it came from is reused. [Evidence.originalSize] says how big the
             * content was, [Evidence.truncated] whether the copy is shorter. Made only for a failed call. A negative [capBytes] keeps nothing.
             */
            public inline fun of(
                status: Status,
                why: Throwable,
                originalSize: Long,
                available: Int,
                capBytes: Int = DEFAULT_CAP_BYTES,
                byteAt: (Int) -> Byte,
            ): Unreadable {
                val cap = if (capBytes < 0) 0 else capBytes
                val budget = EvidenceBudget(EvidenceLimits.Default.withPerFailureBytes(cap).withTotalBytes(cap.toLong()))
                val kept = budget.capture(originalSize, available, byteAt).copy()
                budget.close()
                return Unreadable(status, why, kept)
            }
        }
    }

    /** The request never left (nothing was written, or the peer said it did not act on it): sending it again is safe. */
    @Value
    public class NotSent(
        public val why: Failure,
    ) : HttpResult<Nothing>

    /** The request left and no usable response came; the server may have acted on it. */
    @Value
    public class NoResponse(
        public val why: Failure,
    ) : HttpResult<Nothing>

    public companion object {
        /**
         * The result for a response with [status]: [value] is called only for a 2xx, to make the content. [retryAfter] and [allowed] are
         * what the response's `Retry-After` and `Allow` fields said, used by the cases that carry them. A 1xx is never a final
         * answer: it is a [NoResponse] whose [why] is [Refused].
         */
        public inline fun <T> of(
            status: Status,
            retryAfter: RetryHint = RetryHint.Unstated,
            allowed: List<Method> = emptyList(),
            value: () -> T,
        ): HttpResult<T> = if (status.code in 200..299) Success(value(), status) else unsuccessful(status, retryAfter, allowed)

        /** The result for a response with [status] that is not a 2xx. */
        @PublishedApi
        internal fun unsuccessful(
            status: Status,
            retryAfter: RetryHint,
            allowed: List<Method>,
        ): HttpResult<Nothing> =
            when (status.code) {
                in 300..399 -> Redirect(status)
                in 400..499 -> clientError(status, retryAfter, allowed)
                in 500..599 -> serverError(status, retryAfter)
                else -> NoResponse(Refused(status, Evidence.None))
            }

        private fun clientError(
            status: Status,
            retryAfter: RetryHint,
            allowed: List<Method>,
        ): ClientError =
            when (status.code) {
                Status.BadRequest.code -> ClientError.BadRequest
                Status.Unauthorized.code -> ClientError.Unauthorized
                Status.PaymentRequired.code -> ClientError.PaymentRequired
                Status.Forbidden.code -> ClientError.Forbidden
                Status.NotFound.code -> ClientError.NotFound
                Status.MethodNotAllowed.code -> ClientError.MethodNotAllowed(allowed)
                Status.NotAcceptable.code -> ClientError.NotAcceptable
                Status.ProxyAuthenticationRequired.code -> ClientError.ProxyAuthenticationRequired
                Status.RequestTimeout.code -> ClientError.RequestTimeout
                Status.Conflict.code -> ClientError.Conflict
                Status.Gone.code -> ClientError.Gone
                Status.LengthRequired.code -> ClientError.LengthRequired
                Status.PreconditionFailed.code -> ClientError.PreconditionFailed
                Status.ContentTooLarge.code -> ClientError.ContentTooLarge
                Status.UriTooLong.code -> ClientError.UriTooLong
                Status.UnsupportedMediaType.code -> ClientError.UnsupportedMediaType
                Status.RangeNotSatisfiable.code -> ClientError.RangeNotSatisfiable
                Status.ExpectationFailed.code -> ClientError.ExpectationFailed
                Status.MisdirectedRequest.code -> ClientError.MisdirectedRequest
                Status.UnprocessableContent.code -> ClientError.UnprocessableContent
                Status.TooEarly.code -> ClientError.TooEarly
                Status.UpgradeRequired.code -> ClientError.UpgradeRequired
                Status.PreconditionRequired.code -> ClientError.PreconditionRequired
                Status.TooManyRequests.code -> ClientError.TooManyRequests(retryAfter)
                Status.RequestHeaderFieldsTooLarge.code -> ClientError.RequestHeaderFieldsTooLarge
                Status.UnavailableForLegalReasons.code -> ClientError.UnavailableForLegalReasons
                else -> ClientError.Other(status)
            }

        private fun serverError(
            status: Status,
            retryAfter: RetryHint,
        ): ServerError =
            when (status.code) {
                Status.InternalServerError.code -> ServerError.InternalServerError
                Status.NotImplemented.code -> ServerError.NotImplemented
                Status.BadGateway.code -> ServerError.BadGateway
                Status.ServiceUnavailable.code -> ServerError.ServiceUnavailable(retryAfter)
                Status.GatewayTimeout.code -> ServerError.GatewayTimeout
                Status.HttpVersionNotSupported.code -> ServerError.HttpVersionNotSupported
                Status.NetworkAuthenticationRequired.code -> ServerError.NetworkAuthenticationRequired
                else -> ServerError.Other(status)
            }
    }
}

/**
 * [HttpResult] for a call with its own error type [E]: the cases of [HttpResult] plus [Refused], for a status [E] declares
 * (`@StatusCode`). A `when` over the result names [HttpResult]'s cases and [Refused].
 */
@ExperimentalHttpApi
public sealed interface HttpResultOr<out T, out E> {
    /** The server answered a status the call's error type declares; [error] is its case. */
    @Value
    public class Refused<out E>(
        override val status: Status,
        public val error: E,
    ) : HttpResultOr<Nothing, E>,
        HttpAnswered
}

/** What one live channel (server-sent events, a bidirectional stream) came to. Never thrown. */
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
        public val error: E,
    ) : ChannelResult<Nothing, E>

    /** The channel never opened, for [why]. */
    @Value
    public class NotOpened(
        public val why: Failure,
    ) : ChannelResult<Nothing, Nothing>
}
