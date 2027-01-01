package com.ditchoom.http.h3.server

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.h3.tunnel.UdpProxyUse
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.io.Deadline
import com.ditchoom.transport.TransportConfig
import kotlin.time.Duration

/**
 * What a server has for HTTP/3 alone: how much dynamic QPACK table it grants the client's encoder ([qpackCapacity], RFC 9204), whether it serves WebTransport
 * ([webTransport], draft-ietf-webtrans-http3), and whether it is a UDP proxy ([udpProxy], RFC 9298). What every version has is [HttpServerOptions]. Built from
 * [Default] with one `with…` per field.
 */
@ExperimentalHttpApi
public class H3ServerSettings private constructor(
    /** More than zero enables dynamic QPACK in both directions; zero is static-only, which is always legal. */
    public val qpackCapacity: ByteCount,
    /**
     * The bounds of the WebTransport sessions on a connection. A server from [bindHttp3] offers WebTransport when its `serve` is given an
     * `onWebTransport`, within these limits; for [serveHttp3] on a connection of your own, [WebTransportUse.On] is what offers it.
     */
    public val webTransport: WebTransportUse,
    /** Whether the server is a UDP proxy (RFC 9298), and for whom: [UdpProxyUse.Off] by default. */
    public val udpProxy: UdpProxyUse,
) {
    public fun withQpackCapacity(capacity: ByteCount): H3ServerSettings = H3ServerSettings(capacity, webTransport, udpProxy)

    public fun withWebTransport(use: WebTransportUse): H3ServerSettings = H3ServerSettings(qpackCapacity, use, udpProxy)

    /** This server carrying UDP for its clients as [use] says. On, it offers extended CONNECT and HTTP datagrams, and QUIC datagrams are turned on. */
    public fun withUdpProxy(use: UdpProxyUse): H3ServerSettings = H3ServerSettings(qpackCapacity, webTransport, use)

    override fun toString(): String = "H3ServerSettings(qpackCapacity=$qpackCapacity, webTransport=$webTransport, udpProxy=$udpProxy)"

    public companion object {
        /** Static QPACK only, no WebTransport, no UDP proxy. */
        public val Default: H3ServerSettings = H3ServerSettings(ByteCount.ZERO, WebTransportUse.Off, UdpProxyUse.Off)
    }
}

/**
 * What an HTTP/3 server is told, for [bindHttp3]: [shared], what every version has, and on top [http3], what HTTP/3 has alone. Made from [HttpServerOptions] by
 * [withHttp3].
 *
 * How HTTP/3 keeps the shared ones: a request's stream has a [ServerWaits.head] of its own, which includes the client's QPACK instructions its head needs; past
 * it the stream is reset with H3_REQUEST_CANCELLED and the connection goes on. Content the handler left unread is taken for [ServerWaits.content] in all once it
 * returned. A write policy the app set on the connection's `TransportConfig` stands in for [ServerWaits.write]. QUIC's own idle timeout counts packets, not
 * requests, and ends a silent connection earlier when it is shorter than [ServerWaits.idle].
 */
@ExperimentalHttpApi
public class Http3ServerOptions internal constructor(
    public val shared: HttpServerOptions,
    public val http3: H3ServerSettings,
) {
    public fun withHttp3(settings: H3ServerSettings): Http3ServerOptions = Http3ServerOptions(shared, settings)

    override fun toString(): String = "Http3ServerOptions($shared, $http3)"
}

/** These options for [bindHttp3], with what the server has for HTTP/3 alone. */
@ExperimentalHttpApi
public fun HttpServerOptions.withHttp3(settings: H3ServerSettings): Http3ServerOptions = Http3ServerOptions(this, settings)

/** What one connection is served with, whoever made it. The size of a stream's window is not among it: a connection that is there has its windows. */
internal class Http3Told(
    val waits: ServerWaits = ServerWaits.Default,
    val head: HeadLimits = HeadLimits.Default,
    val http3: H3ServerSettings = H3ServerSettings.Default,
) {
    /** [ServerWaits.head] as the duration the connection's reads count: [Duration.INFINITE] for [Deadline.UntilClosed]. */
    val headDuration: Duration get() = waits.head.toDuration()

    /** [ServerWaits.content] as the duration a request's reads count: [Duration.INFINITE] for [Deadline.UntilClosed]. */
    val contentDuration: Duration get() = waits.content.toDuration()

    /** The connection's config as this server uses it: its writes end after [ServerWaits.write] without progress unless the app set a write policy of its own. */
    fun served(config: TransportConfig): TransportConfig =
        if (config.writePolicy is Deadline.UntilClosed && waits.write is Deadline.Within) config.withWritePolicy(waits.write) else config

    fun with(http3: H3ServerSettings): Http3Told = Http3Told(waits, head, http3)

    companion object {
        fun of(options: Http3ServerOptions): Http3Told = Http3Told(options.shared.waits, options.shared.limits.head, options.http3)
    }
}
