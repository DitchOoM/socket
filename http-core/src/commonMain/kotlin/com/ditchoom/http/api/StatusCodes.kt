@file:Suppress("ktlint:standard:property-naming")

package com.ditchoom.http.api

import com.ditchoom.http.ExperimentalHttpApi

// The error statuses by name, for `@StatusCode(NotFound)`. An annotation argument must be a compile-time constant, and a
// `Status` is not, so these are plain `Int`s with the registered names (RFC 9110 section 15.5 and 15.6). They are the same
// list as the constants of `Status` (400 to 599) and a test fails when the two differ. They are written twice: bare at the top
// level of this package (`@StatusCode(NotFound)`), and inside [StatusCodes] (`@StatusCode(StatusCodes.NotFound)`) for a file
// where a case of your own is called `NotFound` and the bare name means that case. `Status.NotFound` stays a `Status`.

/** The registered error statuses as `Int`s, for `@StatusCode` where a bare name would mean something else. */
@ExperimentalHttpApi
public object StatusCodes {
    /** `400`. */
    public const val BadRequest: Int = 400

    /** `401`. */
    public const val Unauthorized: Int = 401

    /** `402`. */
    public const val PaymentRequired: Int = 402

    /** `403`. */
    public const val Forbidden: Int = 403

    /** `404`. */
    public const val NotFound: Int = 404

    /** `405`. */
    public const val MethodNotAllowed: Int = 405

    /** `406`. */
    public const val NotAcceptable: Int = 406

    /** `407`. */
    public const val ProxyAuthenticationRequired: Int = 407

    /** `408`. */
    public const val RequestTimeout: Int = 408

    /** `409`. */
    public const val Conflict: Int = 409

    /** `410`. */
    public const val Gone: Int = 410

    /** `411`. */
    public const val LengthRequired: Int = 411

    /** `412`. */
    public const val PreconditionFailed: Int = 412

    /** `413`. */
    public const val ContentTooLarge: Int = 413

    /** `414`. */
    public const val UriTooLong: Int = 414

    /** `415`. */
    public const val UnsupportedMediaType: Int = 415

    /** `416`. */
    public const val RangeNotSatisfiable: Int = 416

    /** `417`. */
    public const val ExpectationFailed: Int = 417

    /** `421`. */
    public const val MisdirectedRequest: Int = 421

    /** `422`. */
    public const val UnprocessableContent: Int = 422

    /** `425`. */
    public const val TooEarly: Int = 425

    /** `426`. */
    public const val UpgradeRequired: Int = 426

    /** `428`. */
    public const val PreconditionRequired: Int = 428

    /** `429`. */
    public const val TooManyRequests: Int = 429

    /** `431`. */
    public const val RequestHeaderFieldsTooLarge: Int = 431

    /** `451`. */
    public const val UnavailableForLegalReasons: Int = 451

    /** `500`. */
    public const val InternalServerError: Int = 500

    /** `501`. */
    public const val NotImplemented: Int = 501

    /** `502`. */
    public const val BadGateway: Int = 502

    /** `503`. */
    public const val ServiceUnavailable: Int = 503

    /** `504`. */
    public const val GatewayTimeout: Int = 504

    /** `505`. */
    public const val HttpVersionNotSupported: Int = 505

    /** `507`. */
    public const val InsufficientStorage: Int = 507

    /** `511`. */
    public const val NetworkAuthenticationRequired: Int = 511
}

/** `400`. */
@ExperimentalHttpApi
public const val BadRequest: Int = StatusCodes.BadRequest

/** `401`. */
@ExperimentalHttpApi
public const val Unauthorized: Int = StatusCodes.Unauthorized

/** `402`. */
@ExperimentalHttpApi
public const val PaymentRequired: Int = StatusCodes.PaymentRequired

/** `403`. */
@ExperimentalHttpApi
public const val Forbidden: Int = StatusCodes.Forbidden

/** `404`. */
@ExperimentalHttpApi
public const val NotFound: Int = StatusCodes.NotFound

/** `405`. */
@ExperimentalHttpApi
public const val MethodNotAllowed: Int = StatusCodes.MethodNotAllowed

/** `406`. */
@ExperimentalHttpApi
public const val NotAcceptable: Int = StatusCodes.NotAcceptable

/** `407`. */
@ExperimentalHttpApi
public const val ProxyAuthenticationRequired: Int = StatusCodes.ProxyAuthenticationRequired

/** `408`. */
@ExperimentalHttpApi
public const val RequestTimeout: Int = StatusCodes.RequestTimeout

/** `409`. */
@ExperimentalHttpApi
public const val Conflict: Int = StatusCodes.Conflict

/** `410`. */
@ExperimentalHttpApi
public const val Gone: Int = StatusCodes.Gone

/** `411`. */
@ExperimentalHttpApi
public const val LengthRequired: Int = StatusCodes.LengthRequired

/** `412`. */
@ExperimentalHttpApi
public const val PreconditionFailed: Int = StatusCodes.PreconditionFailed

/** `413`. */
@ExperimentalHttpApi
public const val ContentTooLarge: Int = StatusCodes.ContentTooLarge

/** `414`. */
@ExperimentalHttpApi
public const val UriTooLong: Int = StatusCodes.UriTooLong

/** `415`. */
@ExperimentalHttpApi
public const val UnsupportedMediaType: Int = StatusCodes.UnsupportedMediaType

/** `416`. */
@ExperimentalHttpApi
public const val RangeNotSatisfiable: Int = StatusCodes.RangeNotSatisfiable

/** `417`. */
@ExperimentalHttpApi
public const val ExpectationFailed: Int = StatusCodes.ExpectationFailed

/** `421`. */
@ExperimentalHttpApi
public const val MisdirectedRequest: Int = StatusCodes.MisdirectedRequest

/** `422`. */
@ExperimentalHttpApi
public const val UnprocessableContent: Int = StatusCodes.UnprocessableContent

/** `425`. */
@ExperimentalHttpApi
public const val TooEarly: Int = StatusCodes.TooEarly

/** `426`. */
@ExperimentalHttpApi
public const val UpgradeRequired: Int = StatusCodes.UpgradeRequired

/** `428`. */
@ExperimentalHttpApi
public const val PreconditionRequired: Int = StatusCodes.PreconditionRequired

/** `429`. */
@ExperimentalHttpApi
public const val TooManyRequests: Int = StatusCodes.TooManyRequests

/** `431`. */
@ExperimentalHttpApi
public const val RequestHeaderFieldsTooLarge: Int = StatusCodes.RequestHeaderFieldsTooLarge

/** `451`. */
@ExperimentalHttpApi
public const val UnavailableForLegalReasons: Int = StatusCodes.UnavailableForLegalReasons

/** `500`. */
@ExperimentalHttpApi
public const val InternalServerError: Int = StatusCodes.InternalServerError

/** `501`. */
@ExperimentalHttpApi
public const val NotImplemented: Int = StatusCodes.NotImplemented

/** `502`. */
@ExperimentalHttpApi
public const val BadGateway: Int = StatusCodes.BadGateway

/** `503`. */
@ExperimentalHttpApi
public const val ServiceUnavailable: Int = StatusCodes.ServiceUnavailable

/** `504`. */
@ExperimentalHttpApi
public const val GatewayTimeout: Int = StatusCodes.GatewayTimeout

/** `505`. */
@ExperimentalHttpApi
public const val HttpVersionNotSupported: Int = StatusCodes.HttpVersionNotSupported

/** `507`. */
@ExperimentalHttpApi
public const val InsufficientStorage: Int = StatusCodes.InsufficientStorage

/** `511`. */
@ExperimentalHttpApi
public const val NetworkAuthenticationRequired: Int = StatusCodes.NetworkAuthenticationRequired
