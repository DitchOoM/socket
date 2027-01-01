package com.ditchoom.http.server

import com.ditchoom.http.ExperimentalHttpApi

/**
 * What an HTTP server is told, the same for every version: how long it waits for its client ([waits]), and how much of a request it takes before its
 * handler does ([limits]). Every bind takes it: `bindHttp`, `bindHttp2` and `bindHttp3`. What one version has alone is put on top by an extension of that
 * version's module, and the bind that knows it takes the result.
 *
 * ```kotlin
 * import kotlin.time.Duration.Companion.minutes
 *
 * val options = HttpServerOptions.Default
 *     .withWaits(ServerWaits.Default.withIdle(2.minutes))
 *     .withLimits(ServerLimits.Default.withUnreadBody(1.MiB))
 * ```
 */
@ExperimentalHttpApi
public class HttpServerOptions private constructor(
    public val waits: ServerWaits,
    public val limits: ServerLimits,
) {
    public fun withWaits(waits: ServerWaits): HttpServerOptions = HttpServerOptions(waits, limits)

    public fun withLimits(limits: ServerLimits): HttpServerOptions = HttpServerOptions(waits, limits)

    override fun toString(): String = "HttpServerOptions($waits, $limits)"

    public companion object {
        /** [ServerWaits.Default] and [ServerLimits.Default]. */
        public val Default: HttpServerOptions = HttpServerOptions(ServerWaits.Default, ServerLimits.Default)
    }
}
