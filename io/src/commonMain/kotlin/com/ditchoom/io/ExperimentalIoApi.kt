package com.ditchoom.io

/**
 * Marks the file contract (`com.ditchoom:file`) and the byte verbs added with it (`copy`, [OsCode]) as experimental and
 * opt-in: they are new, no platform engine has proved them yet, and one may change in any release until the file engines
 * and the zero-copy path (the span move behind `copy`) have settled. The marker is dropped from a declaration once every
 * platform's engine passes its conformance kit and a release has shipped it.
 *
 * Opt in with `@OptIn(ExperimentalIoApi::class)` at the call site, or propagate by annotating your own declaration.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.WARNING,
    message =
        "The file contract is experimental and may change until every platform's engine passes its conformance kit. " +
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
