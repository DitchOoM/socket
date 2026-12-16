package com.ditchoom.sansio

/**
 * Marks the sans-io contract as not yet frozen. Every public declaration of sans-io carries it until the 1.0 bar: three
 * protocols run on the contract unchanged, the allocation gates are green and the design review is done. Until then a
 * declaration may change in any release.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@kotlin.annotation.Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
public annotation class ExperimentalSansIoApi
