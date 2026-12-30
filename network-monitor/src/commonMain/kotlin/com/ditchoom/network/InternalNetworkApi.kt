package com.ditchoom.network

/**
 * Marks what this library's own modules share of the network monitor: how a monitor keeps its observations, the engine of one platform and the
 * way back to a process that has installed nothing. It may change or go in any release.
 */
@RequiresOptIn("Shared among this library's own modules. It may change or go in any release.", RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
)
annotation class InternalNetworkApi
