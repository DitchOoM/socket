package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.annotations.DispatchOn
import com.ditchoom.buffer.codec.annotations.DispatchValue
import com.ditchoom.buffer.codec.annotations.ForwardCompatible
import com.ditchoom.buffer.codec.annotations.FramedBy
import com.ditchoom.buffer.codec.annotations.PacketType
import com.ditchoom.buffer.codec.annotations.ProtocolMessage
import com.ditchoom.buffer.codec.annotations.RemainingBytes
import com.ditchoom.buffer.codec.annotations.UnknownVariant
import com.ditchoom.buffer.codec.annotations.UseCodec
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.outcome.Value
import kotlin.jvm.JvmInline

/**
 * An HTTP/3 frame (RFC 9114 §7.1): `Type (i)`, `Length (i)`, `Frame Payload`.
 *
 * This layer models the frame *envelope* only. The payloads of [Data] and
 * [Headers] are kept as opaque [ReadBuffer]s — DATA is request/response body
 * bytes, and a HEADERS payload is a QPACK-encoded field section decoded in a
 * later layer (RFC 9204). [Settings], [GoAway], [MaxPushId] and [CancelPush] are
 * the frames whose payloads are fully structured here. [PushPromise] keeps its
 * promised-request field section opaque (QPACK-encoded), like [Headers].
 *
 * Frame types not modeled explicitly (reserved/GREASE types) decode to [Unknown],
 * which carries the raw type and payload so a receiver can apply RFC 9114 §9's rule
 * of ignoring unknown frame types.
 *
 * The model is **declarative**: `@DispatchOn` + `@FramedBy` + `@ForwardCompatible`
 * generate `Http3FrameCodec` — varint type dispatch, a *computed* varint Length
 * (no `length` field anywhere; the framework derives it from the body on encode
 * and bounds the body with it on decode), and skip-and-preserve for unknown
 * types. Decode is strict per RFC 9114 §7.1: payload bytes past the identified
 * fields are a `DecodeException` (H3_FRAME_ERROR semantics).
 *
 * Note: the [Data]/[Headers]/[PushPromise]/[Unknown] payload is a
 * position-bearing [ReadBuffer] view over the source bytes (see
 * [ReadBufferViewCodec]) — reading it advances its position, so read it once
 * (or `slice()` it for an independent view). Encoding a frame does *not*
 * consume the payload.
 *
 * Each variant's [Http3FrameType] field is its wire discriminator and must be
 * left at its default — it exists because the generated codec re-reads the
 * type as the variant's first field; it is not a user-settable knob.
 */
@ExperimentalHttpApi
@ProtocolMessage
@DispatchOn(Http3FrameType::class)
@FramedBy(Http3LengthCodec::class, after = "frameType")
@ForwardCompatible(unknown = Http3Frame.Unknown::class)
@InternalHttpApi
public sealed interface Http3Frame {
    /** DATA (type 0x00): opaque message-body bytes. */
    @PacketType(value = 0x00)
    @ProtocolMessage
    public data class Data(
        val frameType: Http3FrameType = Http3FrameType(Http3FrameType.DATA),
        @RemainingBytes @UseCodec(ReadBufferViewCodec::class) val payload: ReadBuffer,
    ) : Http3Frame {
        public constructor(payload: ReadBuffer) : this(Http3FrameType(Http3FrameType.DATA), payload)
    }

    /** HEADERS (type 0x01): a QPACK-encoded field section, opaque at this layer. */
    @PacketType(value = 0x01)
    @ProtocolMessage
    public data class Headers(
        val frameType: Http3FrameType = Http3FrameType(Http3FrameType.HEADERS),
        @RemainingBytes @UseCodec(ReadBufferViewCodec::class) val encodedFieldSection: ReadBuffer,
    ) : Http3Frame {
        public constructor(encodedFieldSection: ReadBuffer) :
            this(Http3FrameType(Http3FrameType.HEADERS), encodedFieldSection)
    }

    /** SETTINGS (type 0x04): a sequence of identifier/value pairs (RFC 9114 §7.2.4). */
    @PacketType(value = 0x04)
    @ProtocolMessage
    public data class Settings(
        val frameType: Http3FrameType = Http3FrameType(Http3FrameType.SETTINGS),
        @RemainingBytes val entries: List<Http3Setting>,
    ) : Http3Frame {
        public constructor(entries: List<Http3Setting>) : this(Http3FrameType(Http3FrameType.SETTINGS), entries)
    }

    /**
     * GOAWAY (type 0x07): the sender is shutting down gracefully (RFC 9114 §7.2.6). On a
     * server→client GOAWAY, [id] is the last client-initiated bidirectional stream id the
     * server may process; the client must not open requests with a higher id.
     */
    @PacketType(value = 0x07)
    @ProtocolMessage
    public data class GoAway(
        val frameType: Http3FrameType = Http3FrameType(Http3FrameType.GOAWAY),
        @UseCodec(VarIntCodec::class) val id: Long,
    ) : Http3Frame {
        public constructor(id: Long) : this(Http3FrameType(Http3FrameType.GOAWAY), id)
    }

    /** MAX_PUSH_ID (type 0x0d): the maximum push id the client will accept (RFC 9114 §7.2.7). */
    @PacketType(value = 0x0d)
    @ProtocolMessage
    public data class MaxPushId(
        val frameType: Http3FrameType = Http3FrameType(Http3FrameType.MAX_PUSH_ID),
        @UseCodec(VarIntCodec::class) val pushId: Long,
    ) : Http3Frame {
        public constructor(pushId: Long) : this(Http3FrameType(Http3FrameType.MAX_PUSH_ID), pushId)
    }

    /** CANCEL_PUSH (type 0x03): request cancellation of a server push (RFC 9114 §7.2.3). */
    @PacketType(value = 0x03)
    @ProtocolMessage
    public data class CancelPush(
        val frameType: Http3FrameType = Http3FrameType(Http3FrameType.CANCEL_PUSH),
        @UseCodec(VarIntCodec::class) val pushId: Long,
    ) : Http3Frame {
        public constructor(pushId: Long) : this(Http3FrameType(Http3FrameType.CANCEL_PUSH), pushId)
    }

    /**
     * PUSH_PROMISE (type 0x05, RFC 9114 §7.2.5): the server promises a future server push, naming
     * it by [pushId] and carrying the *promised request*'s QPACK-encoded field section (kept opaque
     * here, like [Headers] — decoded a layer up). Appears interleaved on a client request stream
     * before/among the response frames.
     */
    @PacketType(value = 0x05)
    @ProtocolMessage
    public data class PushPromise(
        val frameType: Http3FrameType = Http3FrameType(Http3FrameType.PUSH_PROMISE),
        @UseCodec(VarIntCodec::class) val pushId: Long,
        @RemainingBytes @UseCodec(ReadBufferViewCodec::class) val encodedFieldSection: ReadBuffer,
    ) : Http3Frame {
        public constructor(pushId: Long, encodedFieldSection: ReadBuffer) :
            this(Http3FrameType(Http3FrameType.PUSH_PROMISE), pushId, encodedFieldSection)
    }

    /**
     * PRIORITY_UPDATE for a request stream (type 0xF0700, RFC 9218 §7.1): a client's new priority for the request on stream
     * [prioritizedElementId], as [priorityFieldValue], the text of a Priority header field (§5), ASCII. Sent only on the
     * control stream, only by a client.
     */
    @PacketType(value = 0xF0700)
    @ProtocolMessage
    public data class PriorityUpdateRequest(
        val frameType: Http3FrameType = Http3FrameType(Http3FrameType.PRIORITY_UPDATE_REQUEST),
        @UseCodec(VarIntCodec::class) val prioritizedElementId: Long,
        @RemainingBytes @UseCodec(ReadBufferViewCodec::class) val priorityFieldValue: ReadBuffer,
    ) : Http3Frame {
        public constructor(prioritizedElementId: Long, priorityFieldValue: ReadBuffer) :
            this(Http3FrameType(Http3FrameType.PRIORITY_UPDATE_REQUEST), prioritizedElementId, priorityFieldValue)
    }

    /** PRIORITY_UPDATE for a pushed response (type 0xF0701, RFC 9218 §7.1): as [PriorityUpdateRequest], naming a push id. */
    @PacketType(value = 0xF0701)
    @ProtocolMessage
    public data class PriorityUpdatePush(
        val frameType: Http3FrameType = Http3FrameType(Http3FrameType.PRIORITY_UPDATE_PUSH),
        @UseCodec(VarIntCodec::class) val prioritizedElementId: Long,
        @RemainingBytes @UseCodec(ReadBufferViewCodec::class) val priorityFieldValue: ReadBuffer,
    ) : Http3Frame {
        public constructor(prioritizedElementId: Long, priorityFieldValue: ReadBuffer) :
            this(Http3FrameType(Http3FrameType.PRIORITY_UPDATE_PUSH), prioritizedElementId, priorityFieldValue)
    }

    /**
     * Any frame whose type is not modeled above — reserved types or GREASE
     * ([Http3FrameType.isReserved]). The `@ForwardCompatible` sink: [type] preserves the full
     * 62-bit type value and [payload] the framed body, re-emitted verbatim on encode (in the
     * type's canonical minimal varint encoding) so receivers can round-trip frames they ignore.
     */
    @UnknownVariant
    @Value
    public class Unknown(
        public val type: Long,
        public val payload: ReadBuffer,
    ) : Http3Frame
}

/**
 * The HTTP/3 frame Type varint — the `@DispatchOn` discriminator of [Http3Frame].
 * The companion carries the type codes (RFC 9114 §11.2.1) the rest of the module
 * references as `Http3FrameType.DATA` etc.
 */
@ExperimentalHttpApi
@JvmInline
@ProtocolMessage
@InternalHttpApi
public value class Http3FrameType(
    @UseCodec(VarIntCodec::class) public val raw: Long,
) {
    /**
     * Dispatch projection, clamped: a frame type is a 62-bit varint and an
     * out-of-`Int`-range type must NOT alias onto a known small type via
     * truncation (`(2^32).toInt() == 0` would dispatch as DATA). `-1` never
     * matches a `@PacketType`, so oversized types fall through to the
     * [Http3Frame.Unknown] preserve arm.
     */
    @DispatchValue
    public val type: Int get() = if (raw in 0..Int.MAX_VALUE.toLong()) raw.toInt() else -1

    public companion object {
        public const val DATA: Long = 0x00
        public const val HEADERS: Long = 0x01
        public const val CANCEL_PUSH: Long = 0x03
        public const val SETTINGS: Long = 0x04
        public const val PUSH_PROMISE: Long = 0x05
        public const val GOAWAY: Long = 0x07
        public const val MAX_PUSH_ID: Long = 0x0d

        /** PRIORITY_UPDATE of a request stream (RFC 9218 §7.1). */
        public const val PRIORITY_UPDATE_REQUEST: Long = 0xF0700

        /** PRIORITY_UPDATE of a pushed response (RFC 9218 §7.1). */
        public const val PRIORITY_UPDATE_PUSH: Long = 0xF0701

        /** Whether [Http3Frame] has a variant for [type]. A frame of any other type is an [Http3Frame.Unknown]. */
        internal fun isKnown(type: Long): Boolean =
            when (type) {
                DATA, HEADERS, CANCEL_PUSH, SETTINGS, PUSH_PROMISE, GOAWAY, MAX_PUSH_ID,
                PRIORITY_UPDATE_REQUEST, PRIORITY_UPDATE_PUSH,
                -> true
                else -> false
            }

        /**
         * Reserved "GREASE" frame types of the form `0x1f * N + 0x21` for N ≥ 0
         * (RFC 9114 §7.2.8). These exist only to exercise the ignore-unknown rule
         * and carry no semantics.
         */
        public fun isReserved(type: Long): Boolean = type >= 0x21 && (type - 0x21) % 0x1f == 0L

        /**
         * Frame types defined in HTTP/2 ([RFC 9113]) that have no HTTP/3 counterpart and are therefore
         * *reserved* in HTTP/3 (RFC 9114 §11.2.1): PRIORITY (0x02), PING (0x06), WINDOW_UPDATE (0x08),
         * CONTINUATION (0x09). Unlike GREASE ([isReserved]) / unknown extension types — which a receiver
         * ignores (RFC 9114 §9) — these MUST NOT be sent, and their receipt MUST be treated as a
         * connection error of type H3_FRAME_UNEXPECTED (RFC 9114 §7.1).
         */
        public fun isReservedHttp2(type: Long): Boolean = type == 0x02L || type == 0x06L || type == 0x08L || type == 0x09L
    }
}

/**
 * One SETTINGS entry: a varint [identifier] and its varint [value].
 *
 * `@ProtocolMessage` generates `Http3SettingCodec` (two QUIC varints via [VarIntCodec]).
 */
@ExperimentalHttpApi
@ProtocolMessage
@InternalHttpApi
public data class Http3Setting(
    @UseCodec(VarIntCodec::class) val identifier: Long,
    @UseCodec(VarIntCodec::class) val value: Long,
)

/** Known SETTINGS identifiers (RFC 9114 §7.2.4.1 / RFC 9204 §5). */
@ExperimentalHttpApi
@InternalHttpApi
public object Http3SettingId {
    public const val QPACK_MAX_TABLE_CAPACITY: Long = 0x01
    public const val MAX_FIELD_SECTION_SIZE: Long = 0x06
    public const val QPACK_BLOCKED_STREAMS: Long = 0x07

    /** RFC 9220 — required by the Extended CONNECT used for WebTransport. */
    public const val ENABLE_CONNECT_PROTOCOL: Long = 0x08

    /** RFC 9297 — HTTP Datagrams. Value 1 enables them; required by WebTransport. */
    public const val H3_DATAGRAM: Long = 0x33

    /**
     * draft-ietf-webtrans-http3 — the maximum number of concurrent WebTransport sessions the
     * endpoint is willing to accept. A non-zero value (together with [ENABLE_CONNECT_PROTOCOL]
     * and [H3_DATAGRAM]) signals WebTransport support; 0 / absent means the peer accepts none.
     */
    public const val WEBTRANSPORT_MAX_SESSIONS: Long = 0xc671706a

    /**
     * Legacy WebTransport toggle from draft-02 (`SETTINGS_ENABLE_WEBTRANSPORT`). Superseded by
     * [WEBTRANSPORT_MAX_SESSIONS] but advertised alongside it for interop with older peers.
     */
    public const val ENABLE_WEBTRANSPORT: Long = 0x2b603742

    /**
     * `SETTINGS_WT_ENABLED` (draft-ietf-webtrans-http3-17 §3.1): a server sends 1 to offer WebTransport over HTTP/3;
     * a client's copy only names the version it supports (§7.1). A value above 1 from a server is H3_SETTINGS_ERROR.
     */
    public const val WT_ENABLED: Long = 0x20b8933b

    /** `SETTINGS_WT_INITIAL_MAX_STREAMS_UNI` (draft-17 §9.2): a non-zero value asks for session flow control. */
    public const val WT_INITIAL_MAX_STREAMS_UNI: Long = 0x2b64

    /** `SETTINGS_WT_INITIAL_MAX_STREAMS_BIDI` (draft-17 §9.2): a non-zero value asks for session flow control. */
    public const val WT_INITIAL_MAX_STREAMS_BIDI: Long = 0x2b65

    /** `SETTINGS_WT_INITIAL_MAX_DATA` (draft-17 §9.2): a non-zero value asks for session flow control. */
    public const val WT_INITIAL_MAX_DATA: Long = 0x2b61

    /**
     * Setting identifiers defined in HTTP/2 ([RFC 9113]) that have no HTTP/3 counterpart and are
     * therefore *reserved* in HTTP/3 (RFC 9114 §11.2.2): `ENABLE_PUSH` (0x02), `MAX_CONCURRENT_STREAMS`
     * (0x03), `INITIAL_WINDOW_SIZE` (0x04), `MAX_FRAME_SIZE` (0x05). They MUST NOT be sent on an HTTP/3
     * SETTINGS frame, and a receiver MUST treat their presence as a connection error of type
     * H3_SETTINGS_ERROR (RFC 9114 §7.2.4.1). (0x01/0x06/0x07 keep their HTTP/2 meanings in HTTP/3 and
     * are not reserved.)
     */
    public val RESERVED_HTTP2_IDS: Set<Long> = setOf(0x02, 0x03, 0x04, 0x05)
}

/**
 * Unidirectional stream-type prefixes (RFC 9114 §6.2 / §11.2.1): the first varint on a
 * uni stream identifies its role. A client opens [CONTROL] + the two QPACK streams; the
 * server opens its own set. Unknown types are reserved/GREASE and ignored.
 */
@ExperimentalHttpApi
@InternalHttpApi
public object Http3StreamType {
    public const val CONTROL: Long = 0x00
    public const val PUSH: Long = 0x01
    public const val QPACK_ENCODER: Long = 0x02
    public const val QPACK_DECODER: Long = 0x03
}

/**
 * The three unidirectional streams a peer may open **exactly once** each: the control stream
 * (RFC 9114 §6.2) and the two QPACK instruction streams (RFC 9204 §4.2). A second instance of any of
 * them is a connection error of type `H3_STREAM_CREATION_ERROR` — see
 * [Http3Violation.Streams.DuplicateCriticalStream] and `CriticalStreamGuard`.
 *
 * An enum rather than the bare [Http3StreamType] varint, so that "which critical stream" cannot be
 * asked about [Http3StreamType.PUSH] or a GREASE type — those are legitimately repeatable, and a
 * duplicate-detection state keyed by a raw `Long` would happily and wrongly accept them.
 */
@ExperimentalHttpApi
public enum class CriticalStreamType(
    /** The §6.2 stream-type prefix that identifies this stream on the wire. */
    public val wireType: Long,
    /** How the stream is named in a diagnostic. */
    public val label: String,
) {
    CONTROL(Http3StreamType.CONTROL, "control"),
    QPACK_ENCODER(Http3StreamType.QPACK_ENCODER, "QPACK encoder"),
    QPACK_DECODER(Http3StreamType.QPACK_DECODER, "QPACK decoder"),
}
