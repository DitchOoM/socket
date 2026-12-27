package com.ditchoom.io

/**
 * Marks a declaration as part of the I/O layer's own seams (`drive`, the chunk machinery, the owned loop): public
 * only so socket's other modules can reach it, never a supported consumer API. It changes without deprecation and
 * without a semver guarantee.
 *
 * What the author of a protocol or an engine builds on (a [ByteLink], the datagram link, its host and its machine) is marked
 * [com.ditchoom.sansio.EngineApi] instead, which promises its shape.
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
