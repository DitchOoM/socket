package com.ditchoom.transport.loop

/**
 * The owned-loop parts the DitchOoM transports share (TCP, UDP, QUIC): not an API for applications. Everything public
 * in this module carries it, so a use outside the transports is a compile error.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.TYPEALIAS,
    AnnotationTarget.CONSTRUCTOR,
)
public annotation class InternalSocketLoopApi
