package com.ditchoom.websocket

import com.ditchoom.outcome.Value
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.PeerPolicy
import com.ditchoom.sansio.Tolerable
import com.ditchoom.sansio.Violation
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The type of a data message (RFC 6455 §5.6). An open set: extension opcodes would join it. */
@JvmInline
public value class WsKind private constructor(
    /** The opcode the message's first frame carries. */
    public val opcode: Int,
) {
    override fun toString(): String =
        when (this) {
            Text -> "WsKind.Text"
            Binary -> "WsKind.Binary"
            else -> "WsKind($opcode)"
        }

    public companion object {
        /** UTF-8 text: the carrier checks every byte, invalid text ends the connection with 1007. */
        public val Text: WsKind = WsKind(1)

        /** Bytes. */
        public val Binary: WsKind = WsKind(2)

        internal fun ofOpcode(opcode: Int): WsKind = if (opcode == 1) Text else Binary
    }
}

/**
 * Where the carrier ends an outbound message for the machine above. An open set.
 *
 * - [EachFlush]: what the machine writes in one flush is one message, and a `cut(EndOfMessage)` inside a flush also
 *   ends one. For byte-stream protocols (MQTT over WebSocket), which never mark their units.
 * - [AtMark]: only `cut(Mark.EndOfMessage)` (or a link with that mark) ends a message; bytes written without one go
 *   out as fragments of a message that continues. For message protocols (graphql-transport-ws, STOMP).
 */
@JvmInline
public value class WsBoundary private constructor(
    public val id: Int,
) {
    override fun toString(): String = if (this == EachFlush) "WsBoundary.EachFlush" else "WsBoundary.AtMark"

    public companion object {
        public val EachFlush: WsBoundary = WsBoundary(0)
        public val AtMark: WsBoundary = WsBoundary(1)
    }
}

/** A subprotocol name offered in `Sec-WebSocket-Protocol` (RFC 6455 §1.9). */
@JvmInline
public value class Subprotocol(
    public val text: String,
) {
    public companion object {
        /** MQTT over WebSocket (MQTT 3.1.1 §6, MQTT 5 §6). */
        public val Mqtt: Subprotocol = Subprotocol("mqtt")

        /** GraphQL over WebSocket, the `graphql-transport-ws` protocol. */
        public val GraphqlTransportWs: Subprotocol = Subprotocol("graphql-transport-ws")
    }
}

/**
 * Whether one direction of permessage-deflate keeps its LZ77 window from message to message (RFC 7692 §7.1.1).
 * [Kept] compresses small, repetitive messages far better; [Reset] costs memory only while a message is in flight.
 */
@JvmInline
public value class Takeover private constructor(
    public val id: Int,
) {
    override fun toString(): String = if (this == Kept) "Takeover.Kept" else "Takeover.Reset"

    public companion object {
        public val Kept: Takeover = Takeover(0)
        public val Reset: Takeover = Takeover(1)
    }
}

/** Message compression the client offers in its upgrade request. */
public sealed interface WsCompression {
    /** No extension offered: every message goes as it is. */
    public data object Off : WsCompression {
        override fun toString(): String = "WsCompression.Off"
    }
}

/**
 * permessage-deflate (RFC 7692), what the client offers. The server's answer decides: it may ask either side not to
 * keep its window, and narrow the client's window where this platform offered `client_max_window_bits` (zlib
 * platforms: Apple, Linux, Node). The JVM and Android deflate only with a 15-bit window, so they never offer it.
 *
 * Built from [Default] with one `with…` per field.
 */
@Value
public class PerMessageDeflate private constructor(
    /** zlib level, 1 (fastest) to 9 (smallest). */
    public val level: Int,
    /** What the client asks of its own window: [Takeover.Reset] offers `client_no_context_takeover`. */
    public val client: Takeover,
    /** What the client asks of the server's window: [Takeover.Reset] offers `server_no_context_takeover`. */
    public val server: Takeover,
) : WsCompression {
    /** @throws DeflateLevelOutOfRange when [level] is outside 1..9. */
    public fun withLevel(level: Int): PerMessageDeflate {
        if (level !in 1..9) throw DeflateLevelOutOfRange(level)
        return PerMessageDeflate(level, client, server)
    }

    public fun withClient(takeover: Takeover): PerMessageDeflate = PerMessageDeflate(level, takeover, server)

    public fun withServer(takeover: Takeover): PerMessageDeflate = PerMessageDeflate(level, client, takeover)

    override fun toString(): String = "PerMessageDeflate(level=$level, client=$client, server=$server)"

    public companion object {
        /** Level 6 (zlib's default), context takeover both ways (what OkHttp and Netty default to). */
        public val Default: PerMessageDeflate = PerMessageDeflate(6, Takeover.Kept, Takeover.Kept)
    }
}

/** [PerMessageDeflate.withLevel] was given [level], outside 1..9. */
public class DeflateLevelOutOfRange(
    public val level: Int,
) : IllegalArgumentException() {
    override fun toString(): String = "DeflateLevelOutOfRange($level)"
}

/**
 * One WebSocket upgrade: where to ([host], [path]) and how. Built with the constructor and one `with…` per field,
 * each returning a new value.
 *
 * ```
 * val request = WsRequest("broker.example.com", "/mqtt").withSubprotocol(Subprotocol.Mqtt).withCompression(PerMessageDeflate.Default)
 * ```
 */
public class WsRequest private constructor(
    /** The `Host` field: the authority, with the port when it is not the scheme's default. */
    public val host: String,
    /** The request target: path and query. */
    public val path: String,
    /** Offered in order of preference; the server picks at most one. */
    public val subprotocols: List<Subprotocol>,
    public val compression: WsCompression,
    /** The type of the messages the machine above sends, unless it sets one per message ([WsMessages.sending]). */
    public val kind: WsKind,
    public val boundary: WsBoundary,
    /** From the first byte written to the 101 read; past it the link ends with `End.Failed.Bound.Deadline`. */
    public val handshakeWithin: Duration,
    /** From our close frame (or the peer's) to the link's end; past it the carrier aborts the link. */
    public val closeWithin: Duration,
    /** How long a probe's ping waits for its pong before the link ends with `End.Failed.Bound.Deadline`. */
    public val probeWithin: Duration,
    /** Extra request fields, in order (authorization, origin, cookies). */
    public val fields: List<Pair<FieldName, String>>,
    /** Whether a browser dials `ws` or `wss`: no transport beneath it says. Ignored where a transport carries the upgrade. */
    public val scheme: WsScheme,
    /** How this client treats the server: the rules it lets pass (none by default: strict). The slot every protocol's settings hold. */
    public val peer: PeerPolicy<WsViolation>,
) {
    public constructor(host: String, path: String) :
        this(
            host,
            path,
            emptyList(),
            WsCompression.Off,
            WsKind.Binary,
            WsBoundary.EachFlush,
            10.seconds,
            5.seconds,
            10.seconds,
            emptyList(),
            WsScheme.Plain,
            PeerPolicy.strict(),
        )

    /** Offers [protocol] after any offered before. */
    public fun withSubprotocol(protocol: Subprotocol): WsRequest =
        WsRequest(
            host,
            path,
            subprotocols + protocol,
            compression,
            kind,
            boundary,
            handshakeWithin,
            closeWithin,
            probeWithin,
            fields,
            scheme,
            peer,
        )

    public fun withCompression(compression: WsCompression): WsRequest =
        WsRequest(
            host,
            path,
            subprotocols,
            compression,
            kind,
            boundary,
            handshakeWithin,
            closeWithin,
            probeWithin,
            fields,
            scheme,
            peer,
        )

    public fun withMessages(kind: WsKind): WsRequest =
        WsRequest(
            host,
            path,
            subprotocols,
            compression,
            kind,
            boundary,
            handshakeWithin,
            closeWithin,
            probeWithin,
            fields,
            scheme,
            peer,
        )

    public fun withBoundary(boundary: WsBoundary): WsRequest =
        WsRequest(
            host,
            path,
            subprotocols,
            compression,
            kind,
            boundary,
            handshakeWithin,
            closeWithin,
            probeWithin,
            fields,
            scheme,
            peer,
        )

    /** @throws WaitOutOfRange when [within] is not positive. */
    public fun withHandshakeWithin(within: Duration): WsRequest =
        WsRequest(
            host,
            path,
            subprotocols,
            compression,
            kind,
            boundary,
            positive(within),
            closeWithin,
            probeWithin,
            fields,
            scheme,
            peer,
        )

    /** @throws WaitOutOfRange when [within] is not positive. */
    public fun withCloseWithin(within: Duration): WsRequest =
        WsRequest(
            host,
            path,
            subprotocols,
            compression,
            kind,
            boundary,
            handshakeWithin,
            positive(within),
            probeWithin,
            fields,
            scheme,
            peer,
        )

    /** @throws WaitOutOfRange when [within] is not positive. */
    public fun withProbeWithin(within: Duration): WsRequest =
        WsRequest(
            host,
            path,
            subprotocols,
            compression,
            kind,
            boundary,
            handshakeWithin,
            closeWithin,
            positive(within),
            fields,
            scheme,
            peer,
        )

    /**
     * Also lets [leaf] pass: `tolerate(WsViolation.InvalidUtf8)` skips the UTF-8 check of text messages. Only a leaf that
     * is `Tolerable` compiles: client masking, the reserved bits and the rest are not.
     */
    public fun <T> tolerate(leaf: T): WsRequest where T : Tolerable<WsViolation>, T : Violation = withPeer(peer.tolerate(leaf))

    /** Treats the server by [peer]: the rules it lets pass. */
    public fun withPeer(peer: PeerPolicy<WsViolation>): WsRequest =
        WsRequest(
            host,
            path,
            subprotocols,
            compression,
            kind,
            boundary,
            handshakeWithin,
            closeWithin,
            probeWithin,
            fields,
            scheme,
            peer,
        )

    public fun withScheme(scheme: WsScheme): WsRequest =
        WsRequest(
            host,
            path,
            subprotocols,
            compression,
            kind,
            boundary,
            handshakeWithin,
            closeWithin,
            probeWithin,
            fields,
            scheme,
            peer,
        )

    /** Adds the request field [name]: [value] after any added before. */
    public fun withField(
        name: FieldName,
        value: String,
    ): WsRequest =
        WsRequest(
            host,
            path,
            subprotocols,
            compression,
            kind,
            boundary,
            handshakeWithin,
            closeWithin,
            probeWithin,
            fields + (name to value),
            scheme,
            peer,
        )

    override fun toString(): String = "WsRequest($host$path, $subprotocols, $compression, $kind, $boundary)"

    private companion object {
        fun positive(within: Duration): Duration {
            if (!within.isPositive()) throw WaitOutOfRange(within)
            return within
        }
    }
}

/** The URL scheme a browser dials. A closed set. */
public sealed interface WsScheme {
    /** `ws`: no TLS. */
    public data object Plain : WsScheme {
        override fun toString(): String = "WsScheme.Plain"
    }

    /** `wss`: TLS. */
    public data object Secure : WsScheme {
        override fun toString(): String = "WsScheme.Secure"
    }
}

/** A `with…Within` of [WsRequest] was given [wait], which is not positive. */
public class WaitOutOfRange(
    public val wait: Duration,
) : IllegalArgumentException() {
    override fun toString(): String = "WaitOutOfRange($wait)"
}
