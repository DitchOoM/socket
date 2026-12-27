package com.ditchoom.http.h3.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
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
@ExperimentalHttpApi
@Value
public class Http3Request(
    public val method: Method,
    public val authority: Authority,
    public val path: RequestTarget,
    public val scheme: Scheme = Scheme.Https,
    public val headers: Fields = Fields.Empty,
    public val body: Http3Content = Http3Content.None,
) {
    // The one derived request this module makes: the same request with other headers (the Priority header of `request(request, priority)`).
    internal fun withHeaders(headers: Fields): Http3Request = Http3Request(method, authority, path, scheme, headers, body)
}

/** The content of an [Http3Request], sent after its HEADERS frame: there before the request is. Content written while the request runs is the `request` overload's, an [Http3Connection.Http3RequestBody]. */
@ExperimentalHttpApi
public sealed interface Http3Content {
    /** No content: the HEADERS frame carries the stream's FIN. */
    public data object None : Http3Content

    /**
     * [content], position to limit, as DATA frames and the FIN. It is read in place and stays the caller's; a retry of the request
     * reads it again from where it started.
     */
    @Value
    public class Bytes(
        public val content: ReadBuffer,
    ) : Http3Content
}
