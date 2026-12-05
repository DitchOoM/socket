package com.ditchoom.http

/**
 * Marks the HTTP family as not yet frozen. Every public declaration of `http-core`, `http1`, `http2`, `http3` and `http`
 * carries it until the family's 1.0 bar: HTTP/1.1, HTTP/2 and HTTP/3 run on `http-core` unchanged. Until then a
 * declaration may change in any release.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
public annotation class ExperimentalHttpApi
