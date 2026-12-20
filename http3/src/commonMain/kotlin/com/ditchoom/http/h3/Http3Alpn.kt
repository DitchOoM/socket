package com.ditchoom.http.h3

import com.ditchoom.transport.tls.ApplicationProtocol

/** HTTP/3's ALPN name, "h3" (RFC 9114 section 3.1): what [com.ditchoom.http.h3.client.connectHttp3] offers and `bindHttp3` accepts over QUIC. */
public val Http3Alpn: ApplicationProtocol = ApplicationProtocol("h3")
