package com.ditchoom.http.h3.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Fields

/**
 * An HTTP/3 request (RFC 9114 §4.1).
 *
 * The mandatory pseudo-header fields (`:method`, `:scheme`, `:authority`, `:path`) are modeled
 * as dedicated properties and always encoded first — pseudo-headers must precede regular
 * [headers] (RFC 9114 §4.3.1). The [body] is sent after the HEADERS frame as DATA frames
 * of at most 16 KiB; the streaming `request` overload writes a body in pieces.
 */
@Value
class Http3Request(
    val method: Method,
    val authority: Authority,
    val path: RequestTarget,
    val scheme: Scheme = Scheme.Https,
    val headers: Fields = Fields.Empty,
    val body: RequestBody = RequestBody.None,
) {
    // The one derived request this module makes: the same request with other headers (the Priority header of `request(request, priority)`).
    internal fun withHeaders(headers: Fields): Http3Request = Http3Request(method, authority, path, scheme, headers, body)
}

/** What a buffered [Http3Request] sends after its HEADERS frame. */
sealed interface RequestBody {
    /** No content: the HEADERS frame carries the stream's FIN. */
    object None : RequestBody {
        override fun toString(): String = "None"
    }

    /**
     * [content], position to limit, as DATA frames and the FIN. It is read in place and stays the caller's; a retry of the request
     * reads it again from where it started.
     */
    @Value
    class Bytes(
        val content: ReadBuffer,
    ) : RequestBody
}
