package com.ditchoom.http.h3.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.sansio.Fields

/**
 * An HTTP/3 request (RFC 9114 §4.1).
 *
 * The mandatory pseudo-header fields (`:method`, `:scheme`, `:authority`, `:path`) are modeled
 * as dedicated properties and always encoded first — pseudo-headers must precede regular
 * [headers] (RFC 9114 §4.3.1). An optional [body] is sent after the HEADERS frame as DATA frames
 * of at most 16 KiB; the streaming `request` overload writes a body in pieces.
 */
data class Http3Request(
    val method: Method,
    val authority: Authority,
    val path: RequestTarget,
    val scheme: Scheme = Scheme.Https,
    val headers: Fields = Fields.Empty,
    val body: ReadBuffer? = null,
)
