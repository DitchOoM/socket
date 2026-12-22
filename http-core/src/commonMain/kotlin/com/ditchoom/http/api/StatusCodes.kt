@file:Suppress("ktlint:standard:property-naming")

package com.ditchoom.http.api

import com.ditchoom.http.ExperimentalHttpApi

// The error statuses by name, for `@StatusCode(NotFound)`. An annotation argument must be a compile-time constant, and a
// `Status` is not, so these are plain `Int`s with the registered names (RFC 9110 section 15.5 and 15.6). They are the same
// list as the constants of `Status` (400 to 599) and a test fails when the two differ. They sit at the top level of this
// package, and `Status.NotFound` stays a `Status`: the two never meet unless both are imported by their bare name.

/** `400`. */
@ExperimentalHttpApi
public const val BadRequest: Int = 400

/** `401`. */
@ExperimentalHttpApi
public const val Unauthorized: Int = 401

/** `402`. */
@ExperimentalHttpApi
public const val PaymentRequired: Int = 402

/** `403`. */
@ExperimentalHttpApi
public const val Forbidden: Int = 403

/** `404`. */
@ExperimentalHttpApi
public const val NotFound: Int = 404

/** `405`. */
@ExperimentalHttpApi
public const val MethodNotAllowed: Int = 405

/** `406`. */
@ExperimentalHttpApi
public const val NotAcceptable: Int = 406

/** `407`. */
@ExperimentalHttpApi
public const val ProxyAuthenticationRequired: Int = 407

/** `408`. */
@ExperimentalHttpApi
public const val RequestTimeout: Int = 408

/** `409`. */
@ExperimentalHttpApi
public const val Conflict: Int = 409

/** `410`. */
@ExperimentalHttpApi
public const val Gone: Int = 410

/** `411`. */
@ExperimentalHttpApi
public const val LengthRequired: Int = 411

/** `412`. */
@ExperimentalHttpApi
public const val PreconditionFailed: Int = 412

/** `413`. */
@ExperimentalHttpApi
public const val ContentTooLarge: Int = 413

/** `414`. */
@ExperimentalHttpApi
public const val UriTooLong: Int = 414

/** `415`. */
@ExperimentalHttpApi
public const val UnsupportedMediaType: Int = 415

/** `416`. */
@ExperimentalHttpApi
public const val RangeNotSatisfiable: Int = 416

/** `417`. */
@ExperimentalHttpApi
public const val ExpectationFailed: Int = 417

/** `421`. */
@ExperimentalHttpApi
public const val MisdirectedRequest: Int = 421

/** `422`. */
@ExperimentalHttpApi
public const val UnprocessableContent: Int = 422

/** `425`. */
@ExperimentalHttpApi
public const val TooEarly: Int = 425

/** `426`. */
@ExperimentalHttpApi
public const val UpgradeRequired: Int = 426

/** `428`. */
@ExperimentalHttpApi
public const val PreconditionRequired: Int = 428

/** `429`. */
@ExperimentalHttpApi
public const val TooManyRequests: Int = 429

/** `431`. */
@ExperimentalHttpApi
public const val RequestHeaderFieldsTooLarge: Int = 431

/** `451`. */
@ExperimentalHttpApi
public const val UnavailableForLegalReasons: Int = 451

/** `500`. */
@ExperimentalHttpApi
public const val InternalServerError: Int = 500

/** `501`. */
@ExperimentalHttpApi
public const val NotImplemented: Int = 501

/** `502`. */
@ExperimentalHttpApi
public const val BadGateway: Int = 502

/** `503`. */
@ExperimentalHttpApi
public const val ServiceUnavailable: Int = 503

/** `504`. */
@ExperimentalHttpApi
public const val GatewayTimeout: Int = 504

/** `505`. */
@ExperimentalHttpApi
public const val HttpVersionNotSupported: Int = 505

/** `511`. */
@ExperimentalHttpApi
public const val NetworkAuthenticationRequired: Int = 511
