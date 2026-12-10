package com.ditchoom.api.proto

/** `GET [path]`: one request and answer, the path relative to the origin. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class GET(
    val path: String,
)

/** `CHANNEL [path]`: a lane the peer may open for as long as it stays open. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class Channel(
    val path: String,
)

/** `SSE [path]`: a lane the origin pushes to and may resume. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class Sse(
    val path: String,
)

/** `PATH [name]`: the parameter that fills `{name}` in the path. */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class Path(
    val name: String,
)

/** `MAX_BYTES [n]`: the largest message of this type a lane carries. */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class MaxBytes(
    val n: Int,
)

/** `STATUS [code]`: the HTTP status a refusal of this type answers with. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.SOURCE)
annotation class Status(
    val code: Int,
)
