@file:OptIn(com.ditchoom.sansio.InternalSansIoApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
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
 * The settings of one HTTP/2 server connection: [protocol] is what it advertises (RFC 9113 §6.5.2) and the bounds it keeps, as
 * the client's; the rest is the server's own. Built from [Default] with one `with…` per field, each returning a new value.
 */
@ExperimentalHttpApi
public class H2ServerSettings private constructor(
    /** SETTINGS_MAX_CONCURRENT_STREAMS and the rest of the advertised settings; its `maxConcurrentStreams` is the size of the stream table. */
    public val protocol: H2Settings,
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
    public val unread: Unread get() = Unread.AtMost(protocol.connectionWindow, protocol.maxConcurrentStreams)

    public fun withProtocol(protocol: H2Settings): H2ServerSettings = H2ServerSettings(protocol, extendedConnect, goodbyeGap, abuse)

    public fun withExtendedConnect(use: ExtendedConnectUse): H2ServerSettings = H2ServerSettings(protocol, use, goodbyeGap, abuse)

    public fun withGoodbyeGap(gap: GoodbyeGap): H2ServerSettings = H2ServerSettings(protocol, extendedConnect, gap, abuse)

    public fun withAbuse(limits: H2AbuseLimits): H2ServerSettings = H2ServerSettings(protocol, extendedConnect, goodbyeGap, limits)

    /** @throws LimitOutOfRange when [streams] is less than one. */
    public fun withMaxConcurrentStreams(streams: Int): H2ServerSettings = withProtocol(protocol.withMaxConcurrentStreams(streams))

    override fun toString(): String = "H2ServerSettings($protocol, extendedConnect=$extendedConnect, goodbyeGap=$goodbyeGap, $abuse)"

    public companion object {
        /** [H2Settings.Default]; no extended CONNECT; the second GOAWAY one round trip after the first; [H2AbuseLimits.Default]. */
        public val Default: H2ServerSettings =
            H2ServerSettings(H2Settings.Default, ExtendedConnectUse.Off, GoodbyeGap.OneRoundTrip, H2AbuseLimits.Default)
    }
}
