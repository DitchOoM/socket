package com.ditchoom.trace

/**
 * What the modules of this library and their test kits share of a trace: the evidence kept of flights that ended, the reads of a live loop
 * and of the system's network state. It may change in any release. An application reads [TraceEvent] through a [TraceSink].
 */
@RequiresOptIn("Shared between the library's own modules; it may change in any release.", RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.TYPEALIAS)
annotation class InternalTraceApi
