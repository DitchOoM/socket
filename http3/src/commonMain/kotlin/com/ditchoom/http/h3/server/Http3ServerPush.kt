package com.ditchoom.http.h3.server

import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Response
import com.ditchoom.sansio.Fields

/**
 * The request a server *promised* it would push (RFC 9114 §4.6 / §7.2.5), decoded from a
 * PUSH_PROMISE frame's field section. Mirrors the pseudo-headers the client would have sent for
 * the same resource, so an application can decide whether it wants the pushed response (and
 * [Http3ServerPush.cancel] it if not).
 */
data class Http3PromisedRequest(
    val method: Method,
    val scheme: Scheme,
    val authority: Authority,
    val path: RequestTarget,
    val headers: Fields,
)

/**
 * A server push (RFC 9114 §4.6) surfaced to the application via [Http3Connection.pushes].
 *
 * A push has two halves that can arrive in either order on the wire: the **promise** (a
 * PUSH_PROMISE frame on a request stream, giving [promisedRequest] and the [pushId]) and the
 * **response** (a server-initiated push stream carrying the actual HEADERS+DATA). A push is
 * emitted to the application as soon as its promise is seen; [response] then suspends until the
 * push stream's response is available (returning immediately if it already arrived).
 *
 * The returned [Http3Response] is consumed exactly like a normal response (body via
 * [Http3Response.body] (`body.retainAll(limit)` keeps it whole), then [Http3Response.close]).
 * If the push isn't wanted, call [cancel] instead of awaiting [response].
 */
class Http3ServerPush internal constructor(
    /** The push id correlating this promise with its push stream (RFC 9114 §4.6). */
    val pushId: Long,
    /** The request the server promised to fulfil with this push. */
    val promisedRequest: Http3PromisedRequest,
    private val take: suspend () -> Http3Response,
    private val onCancel: suspend (Long) -> Unit,
) {
    /**
     * Suspends until the pushed response is available and returns it. Throws [Http3StreamException]
     * if the server withdrew the push (a CANCEL_PUSH for this id) or the connection closed before
     * the push stream delivered its response, and [Http3TransportException] when the connection ended before the
     * application took a response that had arrived. Returns immediately if the push stream already arrived.
     */
    suspend fun response(): Http3Response = take()

    /**
     * Decline this push (RFC 9114 §7.2.3): send a CANCEL_PUSH frame for [pushId] on the control
     * stream and reset the push stream if it is already open. Use this instead of [response] when
     * the application does not want the promised resource.
     */
    suspend fun cancel() = onCancel(pushId)
}
