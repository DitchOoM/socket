package com.ditchoom.io.datagram

/**
 * How a loop shares its wait and its memory among hosts ([LinkSeats], [HostMemory]): between this library's own modules. It is no part of the
 * datagram API that keeps its shape, which is marked [com.ditchoom.sansio.EngineApi].
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Between the loops and the links of this library; it changes with either.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CONSTRUCTOR)
annotation class InternalLinkLoopApi
