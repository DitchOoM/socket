package com.ditchoom.transport.tls

/**
 * Marks what switches the check of a server's certificate off, wholly or for its name, or leaves it to the app's own code alone: anybody on the way can answer for the server then.
 *
 * A project that needs it in its tests opts its test source sets in, once:
 *
 * ```kts
 * kotlin.sourceSets.matching { it.name.endsWith("Test") }.configureEach {
 *     languageSettings.optIn("com.ditchoom.transport.tls.InsecureTlsApi")
 * }
 * ```
 *
 * Kotlin alone checks it: Java code sees no marker, and a library that opted in itself can hand such a value to an app that never did.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message =
        "This switches off the check of the server's certificate (its chain, its validity or its name): anybody on the way can answer " +
            "for the server. Trust an authority of your own instead (CertificateCheck.Required.Default.withRoots, " +
            "TrustedRoots.only) or pin the server's key (CertificateCheck.PinnedKey). Tests opt in to InsecureTlsApi.",
)
@MustBeDocumented
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
annotation class InsecureTlsApi
