package com.ditchoom.http.h3

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.RequestHead

/**
 * Which requests an HTTP/3 server may process before the QUIC handshake is confirmed (RFC 8470 §3,
 * RFC 9114 §10.9).
 *
 * A request that arrived as 0-RTT can be a replay of a captured first flight, and the server cannot tell
 * until the handshake is confirmed. A request this answers `true` for runs the moment it arrives; any
 * other early request is held until confirmation and then processed normally, so a client is never
 * asked to retry it. A request on a confirmed connection runs at once either way.
 *
 * The default, [SafeMethods], is the safe methods of RFC 9110 §9.2.1 that can carry no side effect a
 * replay would repeat. Narrow it for a route whose GET is not safe, or widen it for a request a replay
 * cannot harm:
 *
 * ```kotlin
 * val replaySafety = Http3ReplaySafety { request ->
 *     request.target.toString() != "/logout" && Http3ReplaySafety.SafeMethods.isReplaySafe(request)
 * }
 * ```
 */
@ExperimentalHttpApi
public fun interface Http3ReplaySafety {
    /** Whether processing [request] twice is harmless. */
    public fun isReplaySafe(request: RequestHead): Boolean

    public companion object {
        /** GET, HEAD and OPTIONS. */
        public val SafeMethods: Http3ReplaySafety = Http3ReplaySafety { it.method in SAFE_METHODS }

        private val SAFE_METHODS = setOf(Method.Get, Method.Head, Method.Options)
    }
}
