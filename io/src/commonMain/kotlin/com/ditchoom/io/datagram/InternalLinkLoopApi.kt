package com.ditchoom.io.datagram

/**
 * How a loop waits on links and shares memory among hosts: between this library's own modules. It is no part of the datagram API that
 * keeps its shape: a system that waits another way (Windows) adds a case here.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Between the loops and the links of this library; it changes with either.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CONSTRUCTOR)
annotation class InternalLinkLoopApi
