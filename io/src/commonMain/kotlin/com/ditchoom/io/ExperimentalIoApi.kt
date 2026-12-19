package com.ditchoom.io

/**
 * Marks the new io contracts as experimental and opt-in: the file contract (`com.ditchoom:file`) and the byte verbs added with
 * it (`copy`, [OsCode]), the per-datagram facts (`Ecn`, `HopLimit`, `PayloadLimit`, `KernelArrival`), and the message types
 * coming in alpha10. They are new, no platform engine has proved them yet, and one may change in any release.
 *
 * The marker is dropped from a declaration once every platform engine passes its contract kit and a release has shipped it.
 *
 * Opt in with `@OptIn(ExperimentalIoApi::class)` at the call site, or propagate by annotating your own declaration.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.WARNING,
    message =
        "This io contract is experimental and may change until every platform's engine passes its contract kit. " +
            "Opt in with @OptIn(ExperimentalIoApi::class).",
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
annotation class ExperimentalIoApi
