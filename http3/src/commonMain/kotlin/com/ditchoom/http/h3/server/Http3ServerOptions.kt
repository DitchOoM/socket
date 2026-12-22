package com.ditchoom.http.h3.server

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h3.Http3ReplaySafety
import com.ditchoom.http.h3.webtransport.WebTransportUse

/**
 * What an HTTP/3 server's connections are told: how much dynamic QPACK table it grants the peer's encoder ([qpackCapacity], RFC 9204),
 * which requests that arrived as 0-RTT run before the handshake is confirmed ([replaySafety], RFC 8470), and whether it serves WebTransport
 * ([webTransport], draft-ietf-webtrans-http3). Built from [Default] with one `with…` per field.
 */
@ExperimentalHttpApi
public class Http3ServerOptions private constructor(
    /** More than zero enables dynamic QPACK in both directions; zero is static-only, which is always legal. */
    public val qpackCapacity: ByteCount,
    public val replaySafety: Http3ReplaySafety,
    public val webTransport: WebTransportUse,
) {
    public fun withQpackCapacity(capacity: ByteCount): Http3ServerOptions = Http3ServerOptions(capacity, replaySafety, webTransport)

    public fun withReplaySafety(safety: Http3ReplaySafety): Http3ServerOptions = Http3ServerOptions(qpackCapacity, safety, webTransport)

    public fun withWebTransport(use: WebTransportUse): Http3ServerOptions = Http3ServerOptions(qpackCapacity, replaySafety, use)

    override fun toString(): String = "Http3ServerOptions(qpackCapacity=$qpackCapacity, webTransport=$webTransport)"

    public companion object {
        /** Static QPACK only, [Http3ReplaySafety.SafeMethods], no WebTransport. */
        public val Default: Http3ServerOptions = Http3ServerOptions(ByteCount.ZERO, Http3ReplaySafety.SafeMethods, WebTransportUse.Off)
    }
}
