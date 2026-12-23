package com.ditchoom.io

/**
 * Marks a declaration as part of the I/O layer's own seams (ByteLink, drive, the chunk machinery, the owned loop): public
 * only so socket's other modules can reach it, never a supported consumer API. It changes without deprecation and
 * without a semver guarantee.
 *
 * It goes at the beta from the datagram link API (`com.ditchoom.io.datagram`: a link, a host, a machine and their options), whose shape is
 * settled; what only this library's own loops need there is marked [com.ditchoom.io.datagram.InternalLinkLoopApi] instead and stays.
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
    AnnotationTarget.TYPEALIAS,
)
annotation class InternalIoApi
