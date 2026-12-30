package com.ditchoom.http.api

import com.ditchoom.http.ExperimentalHttpApi

// The annotations of a generated HTTP client (`http-ksp`): the whole vocabulary an API interface is written in.
// BINARY retention: KSP reads them from a dependency's klib or jar, reflection never sees them, and they cost nothing
// at run time.

/** `GET [path]`: the path is relative to the origin's root, `{name}` marks a [Path] parameter. */
@ExperimentalHttpApi
@MustBeDocumented
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Get(
    public val path: String,
)

/** `POST [path]`. */
@ExperimentalHttpApi
@MustBeDocumented
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Post(
    public val path: String,
)

/** `PUT [path]`. */
@ExperimentalHttpApi
@MustBeDocumented
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Put(
    public val path: String,
)

/** `DELETE [path]`. */
@ExperimentalHttpApi
@MustBeDocumented
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Delete(
    public val path: String,
)

/** `PATCH [path]`. */
@ExperimentalHttpApi
@MustBeDocumented
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Patch(
    public val path: String,
)

/** `HEAD [path]`: the method returns `Unit` or a result of `Unit`. */
@ExperimentalHttpApi
@MustBeDocumented
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Head(
    public val path: String,
)

/** `OPTIONS [path]`. */
@ExperimentalHttpApi
@MustBeDocumented
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Options(
    public val path: String,
)

/** How a [Path] value is written into the path. Spec-closed. */
@ExperimentalHttpApi
public enum class Encoding {
    /**
     * Percent-encoded as one segment: `/` and every reserved octet are escaped. A value of `.` or `..`, which no escape keeps from naming another
     * path, is refused: the call throws `InvalidSyntax`.
     */
    Segment,

    /** Written as given: `/` stays a separator. Every octet must still be one a request target may hold. */
    Raw,
}

/** Fills `{name}` in the method's path; [name] defaults to the parameter's own name. */
@ExperimentalHttpApi
@MustBeDocumented
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.BINARY)
public annotation class Path(
    public val name: String = "",
    public val encoding: Encoding = Encoding.Segment,
)

/**
 * A query parameter [name] (defaults to the parameter's own name). A `List` or `Array` value repeats it; a `null` value
 * omits it.
 */
@ExperimentalHttpApi
@MustBeDocumented
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.BINARY)
public annotation class Query(
    public val name: String = "",
)

/** A request field [name]; a `null` value omits it. `Idempotency-Key` makes the call replay-safe. */
@ExperimentalHttpApi
@MustBeDocumented
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.BINARY)
public annotation class Header(
    public val name: String,
)

/** A field every request of the method carries, checked when the interface is processed (replaces `@Headers`). */
@ExperimentalHttpApi
@MustBeDocumented
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
@Repeatable
public annotation class StaticHeader(
    public val name: String,
    public val value: String,
)

/** The request content, written by the codec chosen for its type when the interface is processed. */
@ExperimentalHttpApi
@MustBeDocumented
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.BINARY)
public annotation class Body

/**
 * Whether the method may be sent again when the server may have acted on it (retry, a stale keep-alive connection,
 * TLS early data). Without it: [Replay.Safe] for GET, HEAD and OPTIONS without a body, [Replay.Unsafe] otherwise.
 */
@ExperimentalHttpApi
@MustBeDocumented
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.BINARY)
public annotation class Replay(
    public val safety: ReplayAs,
)

/** The argument of [Replay]: an annotation cannot take a value class. Spec-closed. */
@ExperimentalHttpApi
public enum class ReplayAs {
    /** Sending it twice has the effect of sending it once. */
    Safe,

    /** Sending it twice may act twice. */
    Unsafe,
}

/**
 * The status [code] a case of a declared error type stands for: `@StatusCode(NotFound) data object NoSuchRoom : RoomRefused`.
 * Write a named constant ([NotFound], [Conflict]; the list is in `StatusCodes.kt`) or a raw number such as `499`. Only error
 * statuses, 400 to 599, can be declared: `http-ksp` refuses any other at the line, and two cases of one type with the same code.
 * (`Status` is the status type of the client, so the annotation could not keep that name.)
 */
@ExperimentalHttpApi
@MustBeDocumented
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
public annotation class StatusCode(
    public val code: Int,
)
