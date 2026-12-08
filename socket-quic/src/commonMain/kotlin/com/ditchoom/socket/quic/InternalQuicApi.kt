package com.ditchoom.socket.quic

/**
 * Marks what this artifact's sibling modules (HTTP/3, WebTransport, the benchmarks) use of the QUIC engine, public only
 * for them: it changes without deprecation and without a semver guarantee. The engine itself is `internal`.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message =
        "This is what the QUIC artifact shares with its sibling modules, not a supported API: it changes without deprecation " +
            "and without a semver guarantee. Opt in with @OptIn(InternalQuicApi::class) only if you " +
            "accept that a patch release may break you.",
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
annotation class InternalQuicApi
