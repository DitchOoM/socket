@file:OptIn(com.ditchoom.sansio.InternalSansIoApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.NamedFields
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestAuthority
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.http.WaitOutOfRange
import com.ditchoom.http.server.ServerLimits
import com.ditchoom.sansio.LimitOutOfRange
import com.ditchoom.sansio.Unread
import kotlin.time.Duration

/**
 * Where an HTTP/2 server connection hands each request it reads, on the lane. [request] runs once per stream whose request head is
 * well formed (RFC 9113 §8.1.1: a malformed request is reset before any handler is called), and answers where its content and end go.
 * The machine side of the raw `suspend (Request) -> Response` seam; implemented by the call layer. With [ResetAccounting.UntilHandlerReturns]
 * (the default) the layer tells [H2Server.handlerReturned] when each request's handler is done: until then a stream's place in the table is taken
 * even after the stream ended.
 */
@ExperimentalHttpApi
public fun interface H2Requests {
    /**
     * A request head was read: [request] is valid only inside this call (`toHead` copies it). [stream] names the exchange to
     * [H2Server.respond], [H2Server.interim] and [H2Server.reset]; answering inside this call is allowed.
     */
    public fun request(
        request: H2ReceivedRequest,
        stream: H2Stream,
    ): RequestEvents
}

/** What a request asked for, by its pseudo-fields (RFC 9113 §8.3.1, §8.5, RFC 8441 §4). Sealed: a `when` needs no `else`. */
@ExperimentalHttpApi
public sealed interface RequestKind {
    /** An ordinary request: `:method`, `:scheme`, `:path` and, usually, `:authority`. */
    public object Plain : RequestKind {
        override fun toString(): String = "RequestKind.Plain"
    }

    /** A plain CONNECT (RFC 9113 §8.5): `:method` and `:authority` only; the stream is a tunnel to the authority. */
    public object Connect : RequestKind {
        override fun toString(): String = "RequestKind.Connect"
    }

    /**
     * An extended CONNECT (RFC 8441 §4): the stream is a tunnel carrying [protocol], asked for at [path] with [scheme]. Only when the server
     * enabled it ([ExtendedConnectUse.On]). The head's method stays CONNECT and its target is the authority; the path is here.
     */
    public class ExtendedConnect(
        public val protocol: ProtocolName,
        public val scheme: Scheme,
        public val path: RequestTarget,
    ) : RequestKind {
        override fun equals(other: Any?): Boolean =
            other is ExtendedConnect && other.protocol == protocol && other.scheme == scheme && other.path == path

        override fun hashCode(): Int = (protocol.hashCode() * 31 + scheme.hashCode()) * 31 + path.hashCode()

        override fun toString(): String = "RequestKind.ExtendedConnect(${protocol.text} ${scheme.text} ${path.text})"
    }
}

/**
 * A request head as the connection read it, over its decoder's arena: valid only inside the [H2Requests.request] call that lent it.
 * Nothing here allocates until asked: the views are the bytes as sent, and [toHead] is the copy that outlives the call.
 */
@ExperimentalHttpApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface H2ReceivedRequest {
    /** `:method`; a registered method is its constant, any other is built on each call. */
    public val method: Method

    /** What kind of request this is; built on each call for an extended CONNECT only. */
    public val kind: RequestKind

    /** `:scheme` as sent: empty for a plain CONNECT. */
    public fun schemeBytes(): ReadBuffer

    /** `:path` as sent (`*` for a server-wide OPTIONS): empty for a plain CONNECT. */
    public fun pathBytes(): ReadBuffer

    /**
     * The authority this request is for: `:authority`, else Host (RFC 9113 §8.3.1). Read once, before the request was handed over: a request
     * whose Host names another host or port than its `:authority` was refused. The value is built on each call.
     */
    public val authority: RequestAuthority

    /** The fields in order, pseudo-fields excluded; values are views of the bytes read (cookie crumbs as sent: [toHead] joins them, §8.2.3). */
    public val fields: NamedFields

    /**
     * A copy that outlives the call: the target is the path (a plain CONNECT's, its authority), the fields are copied into one arena
     * from [factory], `Host` is `:authority` when the request had one ([fields] keeps the field as sent), and the `cookie` crumbs are joined with `; `.
     */
    public fun toHead(factory: BufferFactory): RequestHead
}

/** Whether a server connection took what it was told to send: an answer, a head, a reset. Sealed: a `when` needs no `else`. */
@ExperimentalHttpApi
public sealed interface H2Answer {
    /** It is the stream's now and goes out as the windows and the link allow. */
    public object Taken : H2Answer {
        override fun toString(): String = "H2Answer.Taken"
    }

    /** The stream is over (reset by either side, or answered already): nothing was recorded. */
    public object StreamGone : H2Answer {
        override fun toString(): String = "H2Answer.StreamGone"
    }

    /** The connection ended or failed: nothing will be written. */
    public object Closed : H2Answer {
        override fun toString(): String = "H2Answer.Closed"
    }

    /** An interim head is waiting to be written for the stream: ask again after the next flush. */
    public object Busy : H2Answer {
        override fun toString(): String = "H2Answer.Busy"
    }

    /** A status of the wrong class: [H2Server.respond] takes a final status (200..599), [H2Server.interim] an informational one (100..199, not 101). */
    public object WrongStatus : H2Answer {
        override fun toString(): String = "H2Answer.WrongStatus"
    }
}

/** Whether a server takes the extended CONNECT method (RFC 8441 §3): it then advertises SETTINGS_ENABLE_CONNECT_PROTOCOL = 1. */
@ExperimentalHttpApi
public sealed interface ExtendedConnectUse {
    /** `:protocol` is a malformed request: no SETTINGS_ENABLE_CONNECT_PROTOCOL is sent. */
    public object Off : ExtendedConnectUse {
        override fun toString(): String = "ExtendedConnectUse.Off"
    }

    /** SETTINGS_ENABLE_CONNECT_PROTOCOL = 1 is sent, and a request with `:protocol` is an [RequestKind.ExtendedConnect]. */
    public object On : ExtendedConnectUse {
        override fun toString(): String = "ExtendedConnectUse.On"
    }
}

/** How long a server waits between its two GOAWAY frames (RFC 9113 §6.8). */
@ExperimentalHttpApi
public sealed interface GoodbyeGap {
    /** The ACK of a PING sent with the first GOAWAY: one round trip, which is what lets a request the client sent meanwhile arrive. */
    public object OneRoundTrip : GoodbyeGap {
        override fun toString(): String = "GoodbyeGap.OneRoundTrip"
    }

    /** A fixed [wait] on the connection's clock, whatever the peer answers. */
    public class Fixed(
        public val wait: Duration,
    ) : GoodbyeGap {
        init {
            if (!wait.isPositive()) throw WaitOutOfRange(wait)
        }

        override fun equals(other: Any?): Boolean = other is Fixed && other.wait == wait

        override fun hashCode(): Int = wait.hashCode()

        override fun toString(): String = "GoodbyeGap.Fixed($wait)"
    }
}

/**
 * What a server has for HTTP/2 alone: what it advertises (RFC 9113 §6.5.2) and the bounds it keeps. What every version has is
 * [com.ditchoom.http.server.HttpServerOptions]: the size of a stream's window is its [ServerLimits.unreadBody], and the size of a head its
 * [ServerLimits.head]. Built from [Default] with one `with…` per field, each returning a new value.
 */
@ExperimentalHttpApi
public class H2ServerSettings private constructor(
    /** SETTINGS_MAX_CONCURRENT_STREAMS, which is also the size of the stream table: the requests of one connection at once. */
    public val maxConcurrentStreams: Int,
    /**
     * The bytes of the bodies of one connection that its handlers have not read, all streams together: past it the client waits. Never less than one stream
     * may have: a [ServerLimits.unreadBody] above it is the connection's window too.
     */
    public val connectionWindow: ByteCount,
    /** SETTINGS_MAX_FRAME_SIZE: the largest frame payload this side reads. */
    public val maxFrameSize: ByteCount,
    /** SETTINGS_HEADER_TABLE_SIZE: the HPACK dynamic table this side keeps for the client's field sections. */
    public val headerTableSize: ByteCount,
    /** How long the client's SETTINGS, and its ACK of ours, may take before the connection fails (§6.5.3). */
    public val settingsWait: Duration,
    /** How long a probe's PING may wait for its ACK. */
    public val pingWait: Duration,
    /** How long after this side's GOAWAY with an error the link may stay before it is aborted. */
    public val closeWait: Duration,
    public val extendedConnect: ExtendedConnectUse,
    public val goodbyeGap: GoodbyeGap,
    /** What the connection bounds against peers that cost it more than they pay: floods, resets, CONTINUATION, dribbled windows. */
    public val abuse: H2AbuseLimits,
) {
    /**
     * What uploads that no handler reads bring one connection: its connection window. Those of streams that were reset, whose handlers have not
     * returned, are outside the window: they take what is left of the transport's room, and then the connection reads on once one returns.
     */
    @InternalHttpApi
    public fun unread(limits: ServerLimits): Unread = Unread.AtMost(windowFor(limits), maxConcurrentStreams)

    private fun windowFor(limits: ServerLimits): ByteCount = maxOf(connectionWindow, limits.unreadBody)

    /** These settings and [limits] as a link takes them. */
    internal fun protocol(limits: ServerLimits): H2Settings =
        H2Settings.Default
            .withMaxConcurrentStreams(maxConcurrentStreams)
            .withStreamWindow(limits.unreadBody)
            .withConnectionWindow(windowFor(limits))
            .withMaxFrameSize(maxFrameSize)
            .withHeaderTableSize(headerTableSize)
            .withHeadLimits(limits.head)
            .withSettingsWait(settingsWait)
            .withPingWait(pingWait)
            .withCloseWait(closeWait)

    // A value is refused here as [H2Settings] refuses it: one place knows what the protocol allows.

    /** @throws LimitOutOfRange when [streams] is less than one. */
    public fun withMaxConcurrentStreams(streams: Int): H2ServerSettings =
        copy(maxConcurrentStreams = H2Settings.Default.withMaxConcurrentStreams(streams).maxConcurrentStreams)

    /** @throws LimitOutOfRange when [bytes] is less than 65535, the window every connection starts with. */
    public fun withConnectionWindow(bytes: ByteCount): H2ServerSettings =
        copy(connectionWindow = H2Settings.Default.withConnectionWindow(bytes).connectionWindow)

    /** @throws LimitOutOfRange when [bytes] is outside 2^14..2^24−1 (§6.5.2). */
    public fun withMaxFrameSize(bytes: ByteCount): H2ServerSettings =
        copy(maxFrameSize = H2Settings.Default.withMaxFrameSize(bytes).maxFrameSize)

    /** @throws LimitOutOfRange when [bytes] is negative. */
    public fun withHeaderTableSize(bytes: ByteCount): H2ServerSettings =
        copy(headerTableSize = H2Settings.Default.withHeaderTableSize(bytes).headerTableSize)

    /** @throws WaitOutOfRange when [wait] is not above zero. */
    public fun withSettingsWait(wait: Duration): H2ServerSettings =
        copy(settingsWait = H2Settings.Default.withSettingsWait(wait).settingsWait)

    /** @throws WaitOutOfRange when [wait] is not above zero. */
    public fun withPingWait(wait: Duration): H2ServerSettings = copy(pingWait = H2Settings.Default.withPingWait(wait).pingWait)

    /** @throws WaitOutOfRange when [wait] is not above zero. */
    public fun withCloseWait(wait: Duration): H2ServerSettings = copy(closeWait = H2Settings.Default.withCloseWait(wait).closeWait)

    public fun withExtendedConnect(use: ExtendedConnectUse): H2ServerSettings = copy(extendedConnect = use)

    public fun withGoodbyeGap(gap: GoodbyeGap): H2ServerSettings = copy(goodbyeGap = gap)

    public fun withAbuse(limits: H2AbuseLimits): H2ServerSettings = copy(abuse = limits)

    private fun copy(
        maxConcurrentStreams: Int = this.maxConcurrentStreams,
        connectionWindow: ByteCount = this.connectionWindow,
        maxFrameSize: ByteCount = this.maxFrameSize,
        headerTableSize: ByteCount = this.headerTableSize,
        settingsWait: Duration = this.settingsWait,
        pingWait: Duration = this.pingWait,
        closeWait: Duration = this.closeWait,
        extendedConnect: ExtendedConnectUse = this.extendedConnect,
        goodbyeGap: GoodbyeGap = this.goodbyeGap,
        abuse: H2AbuseLimits = this.abuse,
    ): H2ServerSettings =
        H2ServerSettings(
            maxConcurrentStreams,
            connectionWindow,
            maxFrameSize,
            headerTableSize,
            settingsWait,
            pingWait,
            closeWait,
            extendedConnect,
            goodbyeGap,
            abuse,
        )

    override fun toString(): String =
        "H2ServerSettings(streams=$maxConcurrentStreams, connectionWindow=$connectionWindow, maxFrameSize=$maxFrameSize, " +
            "headerTableSize=$headerTableSize, settingsWait=$settingsWait, pingWait=$pingWait, closeWait=$closeWait, " +
            "extendedConnect=$extendedConnect, goodbyeGap=$goodbyeGap, $abuse)"

    public companion object {
        /**
         * 100 streams, 16 MiB per connection, and the rest as [H2Settings.Default] has it; no extended CONNECT; the second GOAWAY one round trip after the
         * first; [H2AbuseLimits.Default].
         */
        public val Default: H2ServerSettings =
            with(H2Settings.Default) {
                H2ServerSettings(
                    maxConcurrentStreams,
                    connectionWindow,
                    maxFrameSize,
                    headerTableSize,
                    settingsWait,
                    pingWait,
                    closeWait,
                    ExtendedConnectUse.Off,
                    GoodbyeGap.OneRoundTrip,
                    H2AbuseLimits.Default,
                )
            }
    }
}
