package com.ditchoom.http

/**
 * Marks a declaration the HTTP family's own modules share (`http1`, `http2`, `http3`, `http`). Not for applications: it
 * may change in any release, even after the family's 1.0.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CONSTRUCTOR)
public annotation class InternalHttpApi
