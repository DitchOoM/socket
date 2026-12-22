package com.ditchoom.http.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.transport.tls.ApplicationProtocol

/** HTTP/1.1's ALPN name, "http/1.1" (RFC 7301 section 6): what a client offers when it opens TCP with TLS for HTTP/1.1. */
@ExperimentalHttpApi
public val Http1Alpn: ApplicationProtocol = ApplicationProtocol("http/1.1")

/** HTTP/2's ALPN name, "h2" (RFC 9113 section 3.2): what a client offers when it opens TCP with TLS for HTTP/2. */
@ExperimentalHttpApi
public val Http2Alpn: ApplicationProtocol = ApplicationProtocol("h2")
