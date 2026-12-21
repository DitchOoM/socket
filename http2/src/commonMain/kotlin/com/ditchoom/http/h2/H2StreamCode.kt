package com.ditchoom.http.h2

import com.ditchoom.http.ExperimentalHttpApi

/**
 * The code a stream is reset with: an error code of RFC 9113 section 7, which the peer's read of the stream ends with as
 * `End.PeerReset(code)`. RST_STREAM ends both directions of an HTTP/2 stream (RFC 9113 sections 5.1 and 6.4).
 */
@ExperimentalHttpApi
public class H2StreamCode(
    public val code: H2Code,
) {
    override fun toString(): String = "H2StreamCode($code)"
}
