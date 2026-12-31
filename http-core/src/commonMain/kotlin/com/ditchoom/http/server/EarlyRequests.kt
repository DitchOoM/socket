package com.ditchoom.http.server

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.RequestHead

/**
 * A server's yes to requests in 0-RTT (RFC 8470), and which of them run at once. A request that arrives in a client's first flight can be a
 * replay of a captured one, and the server cannot tell until the handshake is confirmed. So a server that is given this answers a returning
 * client one round trip sooner, for the requests that do no harm when they run twice; every other early request waits for the handshake and
 * then runs as any other, so a client is never asked to send it again. A server that is not given this takes no 0-RTT.
 *
 * [SafeMethods] suits a server whose GET changes nothing. Narrow or widen it for a route:
 *
 * ```kotlin
 * val early = EarlyRequests.of { head ->
 *     if (head.target.toString() == "/logout") EarlyAnswer.Wait else EarlyRequests.SafeMethods.answer(head)
 * }
 * ```
 */
@ExperimentalHttpApi
public class EarlyRequests private constructor(
    private val name: String,
    private val rule: (RequestHead) -> EarlyAnswer,
) {
    /** What becomes of an early request with [head]. */
    public fun answer(head: RequestHead): EarlyAnswer = rule(head)

    override fun toString(): String = "EarlyRequests.$name"

    public companion object {
        /** GET, HEAD and OPTIONS run at once: the safe methods (RFC 9110 section 9.2.1) that a client sends early. */
        public val SafeMethods: EarlyRequests =
            EarlyRequests("SafeMethods") {
                when (it.method) {
                    Method.Get, Method.Head, Method.Options -> EarlyAnswer.RunNow
                    else -> EarlyAnswer.Wait
                }
            }

        /**
         * [rule] says it for each early request, from its head alone. It runs before the request's handler, where the connection is read: it must
         * return at once. A [rule] that throws resets that request, as a handler that throws does.
         */
        public fun of(rule: (RequestHead) -> EarlyAnswer): EarlyRequests = EarlyRequests("of(…)", rule)
    }
}

/** What becomes of a request that arrived in 0-RTT ([EarlyRequests]). */
@ExperimentalHttpApi
public enum class EarlyAnswer {
    /** It runs at once: running it twice does no harm. */
    RunNow,

    /** It runs once the handshake is confirmed, when it cannot be a replay any more. */
    Wait,
}
