package com.ditchoom.http

import com.ditchoom.outcome.CodeBase
import com.ditchoom.outcome.WireCode
import kotlin.jvm.JvmInline

/**
 * A response status code (RFC 9110 §15): three digits, 100 to 599. An open set: any code in range is a status, the
 * registered ones are constants, and an unknown code is understood by its [statusClass]. A [WireCode]: what HTTP/1.1
 * answers a violation with.
 *
 * @throws StatusOutOfRange when [code] is outside `100..599`.
 */
@ExperimentalHttpApi
@JvmInline
public value class Status(
    public val code: Int,
) : WireCode {
    init {
        if (code !in 100..599) throw StatusOutOfRange(code)
    }

    /** The class its first digit names. */
    public val statusClass: StatusClass get() = StatusClass.entries[code / 100 - 1]

    /** A response with this status never has content (RFC 9110 §6.4.1): 1xx, 204, 304. */
    public val forbidsContent: Boolean get() = code < 200 || code == 204 || code == 304

    /** The reason phrase RFC 9110 §15 gives this code; empty for a code it does not name. What a writer sends. */
    public val reasonPhrase: String get() = canonicalReason(this)

    /**
     * A status that asks the client to try later rather than refusing the request: 408, 425, 429, 502, 503, 504. A call
     * answered with one fails [AnsweredLater]; any other non-success fails [AnsweredNo].
     */
    public val asksLater: Boolean get() = code == 408 || code == 425 || code == 429 || code in 502..504

    override val wire: Long get() = code.toLong()

    /** RFC 9110 writes a status as `404`. */
    override val written: CodeBase get() = CodeBase.Decimal

    /** [reasonPhrase]. */
    override val name: String get() = reasonPhrase

    override fun toString(): String = code.toString()

    public companion object {
        public val Continue: Status = Status(100)
        public val SwitchingProtocols: Status = Status(101)
        public val EarlyHints: Status = Status(103)
        public val Ok: Status = Status(200)
        public val Created: Status = Status(201)
        public val Accepted: Status = Status(202)
        public val NonAuthoritativeInformation: Status = Status(203)
        public val NoContent: Status = Status(204)
        public val ResetContent: Status = Status(205)
        public val PartialContent: Status = Status(206)
        public val MultipleChoices: Status = Status(300)
        public val MovedPermanently: Status = Status(301)
        public val Found: Status = Status(302)
        public val SeeOther: Status = Status(303)
        public val NotModified: Status = Status(304)
        public val TemporaryRedirect: Status = Status(307)
        public val PermanentRedirect: Status = Status(308)
        public val BadRequest: Status = Status(400)
        public val Unauthorized: Status = Status(401)
        public val PaymentRequired: Status = Status(402)
        public val Forbidden: Status = Status(403)
        public val NotFound: Status = Status(404)
        public val MethodNotAllowed: Status = Status(405)
        public val NotAcceptable: Status = Status(406)
        public val ProxyAuthenticationRequired: Status = Status(407)
        public val RequestTimeout: Status = Status(408)
        public val Conflict: Status = Status(409)
        public val Gone: Status = Status(410)
        public val LengthRequired: Status = Status(411)
        public val PreconditionFailed: Status = Status(412)
        public val ContentTooLarge: Status = Status(413)
        public val UriTooLong: Status = Status(414)
        public val UnsupportedMediaType: Status = Status(415)
        public val RangeNotSatisfiable: Status = Status(416)
        public val ExpectationFailed: Status = Status(417)
        public val MisdirectedRequest: Status = Status(421)
        public val UnprocessableContent: Status = Status(422)
        public val TooEarly: Status = Status(425)
        public val UpgradeRequired: Status = Status(426)
        public val PreconditionRequired: Status = Status(428)
        public val TooManyRequests: Status = Status(429)
        public val RequestHeaderFieldsTooLarge: Status = Status(431)
        public val UnavailableForLegalReasons: Status = Status(451)
        public val InternalServerError: Status = Status(500)
        public val NotImplemented: Status = Status(501)
        public val BadGateway: Status = Status(502)
        public val ServiceUnavailable: Status = Status(503)
        public val GatewayTimeout: Status = Status(504)
        public val HttpVersionNotSupported: Status = Status(505)
        public val InsufficientStorage: Status = Status(507)
        public val NetworkAuthenticationRequired: Status = Status(511)
    }
}

/** The five classes of status codes (RFC 9110 §15). Spec-closed: the first digit has exactly these meanings. */
@ExperimentalHttpApi
public enum class StatusClass {
    /** 1xx: the request was received, the process continues. */
    Informational,

    /** 2xx: the request was received, understood and accepted. */
    Successful,

    /** 3xx: further action is needed to complete the request. */
    Redirection,

    /** 4xx: the request has bad syntax or cannot be fulfilled. */
    ClientError,

    /** 5xx: the server failed to fulfil a valid request. */
    ServerError,
}

/** A [Status] was given [code], outside `100..599`. */
@ExperimentalHttpApi
public class StatusOutOfRange(
    public val code: Int,
) : IllegalArgumentException() {
    override fun toString(): String = "StatusOutOfRange($code)"
}

private fun canonicalReason(status: Status): String =
    when (status.code) {
        100 -> "Continue"
        101 -> "Switching Protocols"
        103 -> "Early Hints"
        200 -> "OK"
        201 -> "Created"
        202 -> "Accepted"
        203 -> "Non-Authoritative Information"
        204 -> "No Content"
        205 -> "Reset Content"
        206 -> "Partial Content"
        300 -> "Multiple Choices"
        301 -> "Moved Permanently"
        302 -> "Found"
        303 -> "See Other"
        304 -> "Not Modified"
        307 -> "Temporary Redirect"
        308 -> "Permanent Redirect"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        402 -> "Payment Required"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        406 -> "Not Acceptable"
        407 -> "Proxy Authentication Required"
        408 -> "Request Timeout"
        409 -> "Conflict"
        410 -> "Gone"
        411 -> "Length Required"
        412 -> "Precondition Failed"
        413 -> "Content Too Large"
        414 -> "URI Too Long"
        415 -> "Unsupported Media Type"
        416 -> "Range Not Satisfiable"
        417 -> "Expectation Failed"
        421 -> "Misdirected Request"
        422 -> "Unprocessable Content"
        425 -> "Too Early"
        426 -> "Upgrade Required"
        428 -> "Precondition Required"
        429 -> "Too Many Requests"
        431 -> "Request Header Fields Too Large"
        451 -> "Unavailable For Legal Reasons"
        500 -> "Internal Server Error"
        501 -> "Not Implemented"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        504 -> "Gateway Timeout"
        505 -> "HTTP Version Not Supported"
        507 -> "Insufficient Storage"
        511 -> "Network Authentication Required"
        else -> ""
    }
