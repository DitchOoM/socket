package com.ditchoom.sansio

/**
 * Marks what the author of a protocol or of an engine builds on outside this repository: a link that carries bytes or datagrams, the machine a
 * loop drives over it, the loop itself, and what a protocol's client needs to be owned as a connection is. An application that only uses the
 * library never needs it.
 *
 * The promise: within a minor line (5.0.x, 5.1.x) nothing under this marker is removed or changes its shape, so what was compiled against one
 * release runs with the next. Until the beta there is no such line yet: an alpha may still change it, and its release note then says so. An
 * interface comes here only once two independent engines run on it.
 *
 * It is not the marker of this library's own seams. `InternalIoApi`, `InternalSocketApi` and the others like them promise nothing, in no release.
 *
 * Opt in where the protocol or engine is written, once for the module:
 * ```kotlin
 * kotlin { compilerOptions { optIn.add("com.ditchoom.sansio.EngineApi") } }
 * ```
 */
@RequiresOptIn(
    "This is for authors of protocols and engines, not for applications: it keeps its shape within a minor line, and may still change " +
        "before the beta. Opt in with @OptIn(EngineApi::class).",
    RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@kotlin.annotation.Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
public annotation class EngineApi
