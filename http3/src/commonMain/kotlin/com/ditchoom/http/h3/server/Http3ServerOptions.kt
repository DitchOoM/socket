package com.ditchoom.http.h3.server

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h3.Http3ReplaySafety
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.io.Deadline
import com.ditchoom.transport.TransportConfig
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What an HTTP/3 server's connections are told: how much dynamic QPACK table it grants the peer's encoder ([qpackCapacity], RFC 9204),
 * which requests that arrived as 0-RTT run before the handshake is confirmed ([replaySafety], RFC 8470), whether it serves WebTransport
 * ([webTransport], draft-ietf-webtrans-http3), and how long a client may keep it waiting: [headWait], [contentWait] and [writeWait],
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
     * told; the connection goes on. Not a limit on the request as a whole. [Duration.INFINITE] never ends.
     */
    public val headWait: Duration,
    /**
     * How long a request's content may go without a byte arriving while it is owed: past it the request's read fails as a
     * deadline passed. Every byte of content restarts it, and nothing else does. Content the handler left unread is taken for this long
     * in all once it returned. [Duration.INFINITE] never ends.
     */
    public val contentWait: Duration,
    /**
     * How long a write of a response may make no progress (the client has stopped reading, flow control does not reopen): past it
     * the write fails and the stream is reset. Progress restarts it, so it is not a limit for the whole response.
     * [Duration.INFINITE] never ends. A write policy the app set on the connection's `TransportConfig` replaces it.
     */
    public val writeWait: Duration,
) {
    public fun withQpackCapacity(capacity: ByteCount): Http3ServerOptions = copy(qpackCapacity = capacity)

    public fun withReplaySafety(safety: Http3ReplaySafety): Http3ServerOptions = copy(replaySafety = safety)

    public fun withWebTransport(use: WebTransportUse): Http3ServerOptions = copy(webTransport = use)

    /** @throws WaitOutOfRange when [wait] is not above zero. */
    public fun withHeadWait(wait: Duration): Http3ServerOptions = copy(headWait = positive(wait))

    /** @throws WaitOutOfRange when [wait] is not above zero. */
    public fun withContentWait(wait: Duration): Http3ServerOptions = copy(contentWait = positive(wait))

    /** @throws WaitOutOfRange when [wait] is not above zero. */
    public fun withWriteWait(wait: Duration): Http3ServerOptions = copy(writeWait = positive(wait))

    /** The connection's config as this server uses it: its writes end after [writeWait] without progress unless the app set a write policy of its own. */
    internal fun served(config: TransportConfig): TransportConfig =
        if (config.writePolicy is Deadline.UntilClosed &&
            writeWait.isFinite()
        ) {
            config.withWritePolicy(Deadline.Within(writeWait))
        } else {
            config
        }

    private fun copy(
        qpackCapacity: ByteCount = this.qpackCapacity,
        replaySafety: Http3ReplaySafety = this.replaySafety,
        webTransport: WebTransportUse = this.webTransport,
        headWait: Duration = this.headWait,
        contentWait: Duration = this.contentWait,
        writeWait: Duration = this.writeWait,
    ): Http3ServerOptions = Http3ServerOptions(qpackCapacity, replaySafety, webTransport, headWait, contentWait, writeWait)

    override fun toString(): String =
        "Http3ServerOptions(qpackCapacity=$qpackCapacity, webTransport=$webTransport, headWait=$headWait, contentWait=$contentWait, writeWait=$writeWait)"

    public companion object {
        /** Static QPACK only, [Http3ReplaySafety.SafeMethods], no WebTransport, a head within 30 s, a content gap of 60 s, a write that stalls for 60 s. */
        public val Default: Http3ServerOptions =
            Http3ServerOptions(
                ByteCount.ZERO,
                Http3ReplaySafety.SafeMethods,
                WebTransportUse.Off,
                30.seconds,
                60.seconds,
                60.seconds,
            )

        private fun positive(wait: Duration): Duration {
            if (!wait.isPositive()) throw WaitOutOfRange(wait)
            return wait
        }
    }
}

/** A server wait of [Http3ServerOptions] was given [wait], not above zero. The same refusal, by the same name, as the HTTP/1.1 server's. */
public class WaitOutOfRange(
    public val wait: Duration,
) : IllegalArgumentException() {
    override fun toString(): String = "WaitOutOfRange($wait)"
}
