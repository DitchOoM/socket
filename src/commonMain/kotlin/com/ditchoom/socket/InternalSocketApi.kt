package com.ditchoom.socket

/**
 * Marks a declaration as part of socket's own module seams: public only so socket's other modules (`:socket-quic` and
 * its implementations) can reach it, never a supported consumer API. It changes without deprecation and without a
 * semver guarantee.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message =
        "This is a seam between socket's own modules, not a supported API: it changes without deprecation " +
            "and without a semver guarantee.",
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
)
annotation class InternalSocketApi
