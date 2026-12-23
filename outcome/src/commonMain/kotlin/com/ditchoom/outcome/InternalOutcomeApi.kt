package com.ditchoom.outcome

/**
 * Marks what only the socket modules may make: an outcome that is a verdict about the peer. Public so that they reach it, never a
 * supported API: it changes without deprecation.
 */
@RequiresOptIn(
    "Only the socket modules make this outcome, from evidence of the connection itself: it is not a supported API.",
    RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CONSTRUCTOR)
public annotation class InternalOutcomeApi
