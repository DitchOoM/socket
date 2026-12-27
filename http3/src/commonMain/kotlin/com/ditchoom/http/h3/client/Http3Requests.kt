package com.ditchoom.http.h3.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.io.IoDsl
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

/**
 * Sends [request], runs [block] with the response as its receiver (`status`, `headers`, `trailers()` and `body`, a
 * [com.ditchoom.io.ByteIn]) and releases the response however [block] ends, so there is nothing to close:
 *
 * ```
 * connection.request(Http3Request(Method.Get, authority, RequestTarget.Root)) { body.readEach { readInto(out) } }
 * ```
 *
 * [block] runs exactly once, and the bytes a read of the body lends are valid only inside it. A failure to send is thrown
 * as [Http3Connection.request]'s is.
 */
@ExperimentalHttpApi
@OptIn(ExperimentalContracts::class)
public suspend inline fun <R> Http3Connection.request(
    request: Http3Request,
    block: @IoDsl Http3Response.() -> R,
): R {
    contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
    val response = request(request)
    try {
        return response.block()
    } finally {
        response.close()
    }
}
