@file:OptIn(InternalHttpApi::class)

package com.ditchoom.http.h3.server

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.h3.Http3ReplaySafety
import com.ditchoom.http.h3.tunnel.UdpProxyUse
import com.ditchoom.http.h3.webtransport.WebTransportTransport
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.transport
import com.ditchoom.http.positiveWait
import com.ditchoom.io.Deadline
import com.ditchoom.transport.TransportConfig
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What an HTTP/3 server's connections are told: how much dynamic QPACK table it grants the peer's encoder ([qpackCapacity], RFC 9204),
 * which requests that arrived as 0-RTT run before the handshake is confirmed ([replaySafety], RFC 8470), whether it serves WebTransport
 * ([webTransport], draft-ietf-webtrans-http3), whether it is a UDP proxy ([udpProxy], RFC 9298), and how long a client may keep it waiting: [headWait], [contentWait] and [writeWait],
 * named and meant as `H1ServerSettings`' are. A plain connection has no read or write limit of its own, so these are what protect a
 * server against a client that opens a stream and says nothing, stops sending a body, or never reads a response. Built from [Default]
 * with one `with…` per field.
 */
@ExperimentalHttpApi
public class Http3ServerOptions private constructor(
    /** More than zero enables dynamic QPACK in both directions; zero is static-only, which is always legal. */
    public val qpackCapacity: ByteCount,
    public val replaySafety: Http3ReplaySafety,
    public val webTransport: WebTransportUse,
    /**
     * How long a request stream the client opened may take until its HEADERS are here and can be read (a field section may need the client's
     * encoder stream): one wait in all, which nothing restarts. Past it the stream is reset with H3_REQUEST_CANCELLED and the client is
     * told; the connection goes on. Not a limit on the request as a whole. [Deadline.UntilClosed] never ends.
     */
    public val headWait: Deadline,
    /**
     * How long a request's content may go without a byte arriving while it is owed: past it the request's read fails as a
     * deadline passed. Every byte of content restarts it, and nothing else does. Content the handler left unread is taken for this long
     * in all once it returned. [Deadline.UntilClosed] never ends.
     */
    public val contentWait: Deadline,
    /**
     * How long a write of a response may make no progress (the client has stopped reading, flow control does not reopen): past it
     * the write fails and the stream is reset. Progress restarts it, so it is not a limit for the whole response.
     * [Deadline.UntilClosed] never ends. A write policy the app set on the connection's `TransportConfig` replaces it.
     */
    public val writeWait: Deadline,
    /** Whether the server is a UDP proxy (RFC 9298), and for whom: [UdpProxyUse.Off] by default. */
    public val udpProxy: UdpProxyUse,
) {
    public fun withQpackCapacity(capacity: ByteCount): Http3ServerOptions = copy(qpackCapacity = capacity)

    public fun withReplaySafety(safety: Http3ReplaySafety): Http3ServerOptions = copy(replaySafety = safety)

    public fun withWebTransport(use: WebTransportUse): Http3ServerOptions = copy(webTransport = use)

    /** @throws WaitOutOfRange when [wait] is a [Deadline.Within] that is not above zero. */
    public fun withHeadWait(wait: Deadline): Http3ServerOptions = copy(headWait = positiveWait(wait))

    /** @throws WaitOutOfRange when [wait] is a [Deadline.Within] that is not above zero. */
    public fun withContentWait(wait: Deadline): Http3ServerOptions = copy(contentWait = positiveWait(wait))

    /** @throws WaitOutOfRange when [wait] is a [Deadline.Within] that is not above zero. */
    public fun withWriteWait(wait: Deadline): Http3ServerOptions = copy(writeWait = positiveWait(wait))

    /** [headWait] as the duration the connection's reads count: [Duration.INFINITE] for [Deadline.UntilClosed]. */
    internal val headDuration: Duration get() = headWait.toDuration()

    /** [contentWait] as the duration a request's reads count: [Duration.INFINITE] for [Deadline.UntilClosed]. */
    internal val contentDuration: Duration get() = contentWait.toDuration()

    /** This server carrying UDP for its clients as [use] says. On, it offers extended CONNECT and HTTP datagrams, and QUIC datagrams are turned on. */
    public fun withUdpProxy(use: UdpProxyUse): Http3ServerOptions = copy(udpProxy = use)

    /** The connection's config as this server uses it: its writes end after [writeWait] without progress unless the app set a write policy of its own. */
    internal fun served(config: TransportConfig): TransportConfig =
        if (config.writePolicy is Deadline.UntilClosed &&
            writeWait is Deadline.Within
        ) {
            config.withWritePolicy(writeWait)
        } else {
            config
        }

    /** What the QUIC connections must carry for these options: a UDP proxy needs datagrams, as WebTransport does. */
    internal fun transport(): WebTransportTransport =
        when (udpProxy) {
            UdpProxyUse.Off -> webTransport.transport()
            is UdpProxyUse.On -> WebTransportTransport.On
        }

    private fun copy(
        qpackCapacity: ByteCount = this.qpackCapacity,
        replaySafety: Http3ReplaySafety = this.replaySafety,
        webTransport: WebTransportUse = this.webTransport,
        headWait: Deadline = this.headWait,
        contentWait: Deadline = this.contentWait,
        writeWait: Deadline = this.writeWait,
        udpProxy: UdpProxyUse = this.udpProxy,
    ): Http3ServerOptions = Http3ServerOptions(qpackCapacity, replaySafety, webTransport, headWait, contentWait, writeWait, udpProxy)

    override fun toString(): String =
        "Http3ServerOptions(qpackCapacity=$qpackCapacity, webTransport=$webTransport, headWait=$headWait, contentWait=$contentWait, " +
            "writeWait=$writeWait, udpProxy=$udpProxy)"

    public companion object {
        /** Static QPACK only, [Http3ReplaySafety.SafeMethods], no WebTransport, no UDP proxy, a head within 30 s, a content gap of 60 s, a write that stalls for 60 s. */
        public val Default: Http3ServerOptions =
            Http3ServerOptions(
                ByteCount.ZERO,
                Http3ReplaySafety.SafeMethods,
                WebTransportUse.Off,
                Deadline.Within(30.seconds),
                Deadline.Within(60.seconds),
                Deadline.Within(60.seconds),
                UdpProxyUse.Off,
            )
    }
}
