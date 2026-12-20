package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferUnderflowException
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MalformedTextException
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.Value
import com.ditchoom.outcome.WireCode
import kotlin.time.Duration

/**
 * A typed HTTP/3 (RFC 9114 §8.1) / QPACK (RFC 9204 §8.3) protocol violation. This is the reason an
 * [Http3StreamException] is raised — every distinct violation is its own variant carrying its structured
 * context (push ids, setting/frame type codes, an underlying buffer cause, …) rather than a hand-written
 * message string. The RFC application [errorCode] an endpoint puts on the wire is *derived* from the
 * variant, and [describe] renders the human-readable diagnostic from the typed fields. Errors stay typed,
 * never stringly — mirroring the transport layer's sealed error convention.
 */
public sealed interface Http3Violation : End.Violated {
    /** The RFC 9114 §8.1 / RFC 9204 §8.3 application error code for a CONNECTION_CLOSE or stream reset. */
    public val errorCode: Long

    /** A human-readable diagnostic built from this violation's typed fields (used as the exception message). */
    public fun describe(): String

    /** What the link was closed with: [errorCode] as a number, so a log line and an observer name it like any other protocol's. */
    override val code: WireCode get() = RawCode(errorCode)

    /** The part of RFC 9114 / RFC 9204 that defines the rule; the section of one leaf is in its own documentation. */
    override val spec: SpecRef get() = SpecRef("RFC 9114 section 8.1")

    override val at: FrameKind get() = FrameKind.None

    override val evidence: Evidence get() = Evidence.None

    /** `Http3/Violation/Leaf`, the leaf's class name. */
    override val path: String get() = "Http3/Violation/" + (this::class.simpleName ?: "Leaf")

    // --- Frame layer (RFC 9114 §7.1) — H3_FRAME_ERROR ---------------------------------------------

    /** A frame could not be decoded (truncated/oversized payload, bad varint, non-UTF-8 octet, …). */
    @Value
    public class MalformedFrame(
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.FRAME_ERROR

        override fun describe(): String = "malformed HTTP/3 frame" + (cause?.message?.let { ": $it" } ?: "")
    }

    /** A frame whose total size (type + length + body) exceeds the Int-addressable range (§7.1). */
    public data object FrameSizeExceedsAddressableRange : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.FRAME_ERROR

        override fun describe(): String = "HTTP/3 frame size exceeds the addressable range"
    }

    /** A frame of [declaredBytes], more than the [boundBytes] a frame is received in (RFC 9114 §10.5). */
    @Value
    public class FrameOverReadBound(
        val declaredBytes: ByteCount,
        val boundBytes: ByteCount,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.EXCESSIVE_LOAD

        override fun describe(): String = "HTTP/3 frame of $declaredBytes bytes, more than the $boundBytes a frame is received in"
    }

    /** The stream ended mid-frame, leaving [trailingBytes] that don't form a whole frame. */
    @Value
    public class FrameTruncatedAtEnd(
        val trailingBytes: ByteCount,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.FRAME_ERROR

        override fun describe(): String = "stream ended mid-frame: $trailingBytes trailing byte(s)"
    }

    /** The stream ended before a complete QUIC varint (a uni stream-type prefix or WT signal). */
    public data object VarIntTruncatedAtEnd : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.FRAME_ERROR

        override fun describe(): String = "stream ended before a complete varint"
    }

    // --- Stream reset — H3_GENERAL_PROTOCOL_ERROR -------------------------------------------------

    /** The peer reset the stream with [code] while it was being read. */
    @Value
    public class StreamResetByPeer(
        val resetCode: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.GENERAL_PROTOCOL_ERROR

        override fun describe(): String = "stream was reset by the peer"
    }

    // --- Invalid frame in context (RFC 9114 §4.1 / §7.1 / §7.2) — H3_FRAME_UNEXPECTED -------------

    /** A reserved HTTP/2 frame type (§11.2.1) — PRIORITY/PING/WINDOW_UPDATE/CONTINUATION — was received. */
    @Value
    public class ReservedHttp2Frame(
        val type: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.FRAME_UNEXPECTED

        override fun describe(): String = "reserved HTTP/2 frame type 0x${type.toString(16)} received"
    }

    /** A second SETTINGS frame on the control stream (SETTINGS may appear once, §7.2.4). */
    public data object SecondSettingsFrame : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.FRAME_UNEXPECTED

        override fun describe(): String = "a second SETTINGS frame on the control stream"
    }

    /** A server sent PRIORITY_UPDATE, which only a client sends (RFC 9218 §7.1). */
    public data object PriorityUpdateFromServer : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.FRAME_UNEXPECTED

        override fun describe(): String = "PRIORITY_UPDATE received from the server"
    }

    /** A server sent MAX_PUSH_ID, which is client→server only (§7.2.7). */
    public data object MaxPushIdFromServer : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.FRAME_UNEXPECTED

        override fun describe(): String = "MAX_PUSH_ID received from the server"
    }

    /** A PUSH_PROMISE on the control stream — it is a request-stream frame (§7.2.5). */
    public data object PushPromiseOnControlStream : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.FRAME_UNEXPECTED

        override fun describe(): String = "PUSH_PROMISE on the control stream"
    }

    /** A frame of type [frameType] appeared where it is not permitted ([context]). */
    @Value
    public class UnexpectedFrame(
        val frameType: Long,
        val context: Http3FrameContext,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.FRAME_UNEXPECTED

        override fun describe(): String = "unexpected frame type 0x${frameType.toString(16)} ${context.label}"
    }

    // --- Incomplete message (RFC 9114 §4.1) — H3_REQUEST_INCOMPLETE -------------------------------

    /** A request/response/CONNECT stream ended before its HEADERS frame ([context]). */
    @Value
    public class StreamEndedBeforeHeaders(
        val context: Http3FrameContext,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.REQUEST_INCOMPLETE

        override fun describe(): String = "stream ended ${context.label}"
    }

    // --- Malformed message (RFC 9114 §4.1.2 / §4.3) — H3_MESSAGE_ERROR ----------------------------

    /** A response field section had no `:status` pseudo-header. */
    public data object StatusPseudoHeaderMissing : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "response HEADERS missing the :status pseudo-header"
    }

    /** The `:status` pseudo-header value [raw] was not a number. */
    @Value
    public class StatusNotNumeric(
        val raw: String,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "response :status was not a number: \"$raw\""
    }

    /** A required pseudo-header [name] was absent ([inPushPromise] distinguishes request vs PUSH_PROMISE). */
    @Value
    public class MissingPseudoHeader(
        val name: String,
        val inPushPromise: Boolean,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "${if (inPushPromise) "PUSH_PROMISE" else "request HEADERS"} missing the $name pseudo-header"
    }

    // --- SETTINGS (RFC 9114 §7.2.4.1) — H3_SETTINGS_ERROR -----------------------------------------

    /** A reserved HTTP/2 setting identifier (§11.2.2) was received. */
    @Value
    public class ReservedHttp2Setting(
        val identifier: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.SETTINGS_ERROR

        override fun describe(): String = "reserved HTTP/2 setting identifier 0x${identifier.toString(16)} in SETTINGS"
    }

    /** SETTINGS_H3_DATAGRAM (RFC 9297 §2.1.1) carried [value]; it is 0 or 1. */
    @Value
    public class DatagramSettingOutOfRange(
        val value: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.SETTINGS_ERROR

        override fun describe(): String = "SETTINGS_H3_DATAGRAM was $value; only 0 and 1 are defined"
    }

    /** A setting identifier appeared more than once in the SETTINGS frame. */
    @Value
    public class DuplicateSetting(
        val identifier: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.SETTINGS_ERROR

        override fun describe(): String = "duplicate setting identifier 0x${identifier.toString(16)} in SETTINGS"
    }

    // --- Control stream (RFC 9114 §6.2.1) — H3_MISSING_SETTINGS / H3_CLOSED_CRITICAL_STREAM -------

    /** The control stream's first frame (type [frameType]) was not SETTINGS. */
    @Value
    public class FirstControlFrameNotSettings(
        val frameType: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MISSING_SETTINGS

        override fun describe(): String = "control stream's first frame was type 0x${frameType.toString(16)}, expected SETTINGS"
    }

    /** The peer's control stream ended before delivering SETTINGS (a critical stream closed). */
    public data object ControlStreamEndedBeforeSettings : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.CLOSED_CRITICAL_STREAM

        override fun describe(): String = "peer control stream ended before SETTINGS"
    }

    /** A QPACK encoder/decoder stream (a critical stream) was reset by the peer with [code] (RFC 9204 §4.2). */
    @Value
    public class QpackStreamReset(
        val resetCode: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.CLOSED_CRITICAL_STREAM

        override fun describe(): String = "QPACK stream was reset by the peer"
    }

    /**
     * The peer closed its [type] stream while the connection was live.
     *
     * The rule is spelled out twice, once per family of critical stream, and both times as a MUST.
     * RFC 9114 §6.2.1, on the control stream: *"The sender MUST NOT close the control stream, and the
     * receiver MUST NOT request that the sender close the control stream. If **either** control stream is
     * closed at any point, this MUST be treated as a connection error of type H3_CLOSED_CRITICAL_STREAM."*
     * RFC 9204 §4.2, on the QPACK instruction streams: *"The sender MUST NOT close either of these
     * streams, and the receiver MUST NOT request that the sender close either of these streams. Closure
     * of either unidirectional stream type MUST be treated as a connection error of type
     * H3_CLOSED_CRITICAL_STREAM."* "Either" is what makes this one violation shared by both roles: a
     * client closing its own control stream and a server closing its own are the same error, so each
     * endpoint enforces it on the streams it *reads*.
     *
     * Not a conformance nicety. Each of these streams is the only carrier of state the connection keeps
     * using afterwards: the control stream carries GOAWAY / MAX_PUSH_ID / CANCEL_PUSH, the peer's encoder
     * stream is what keeps our `QpackDecoder`'s dynamic table equal to the peer's encoder table, and the
     * peer's decoder stream is what acknowledges our own insertions. Ending the reading child and
     * returning would leave the connection running on machinery the peer has destroyed, and the first
     * field section that references the dynamic table would then block on a Required Insert Count
     * nothing will ever raise.
     *
     * §8.1 defines the code as "A stream required by the HTTP/3 connection was **closed or reset**", so a
     * RESET_STREAM lands here too; [QpackStreamReset] is the same code named by the QPACK instruction
     * readers, which see a reset as a distinct read result.
     *
     * Deliberately **not** routed through `abandonStalledStream`: that names a stall and sends
     * STOP_SENDING, and a stream the peer has already closed neither stalled nor needs to be asked to
     * stop. The report is a CONNECTION_CLOSE, not a per-stream signal.
     */
    @Value
    public class ClosedCriticalStream(
        val type: CriticalStreamType,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.CLOSED_CRITICAL_STREAM

        override fun describe(): String = "peer closed its ${type.label} stream, which must stay open for the life of the connection"
    }

    // --- Push (RFC 9114 §4.6 / §7.2.7) — H3_ID_ERROR / H3_REQUEST_CANCELLED -----------------------

    /** A server push arrived though MAX_PUSH_ID was never sent (push disabled). */
    public data object PushDisabled : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.ID_ERROR

        override fun describe(): String = "received a push but MAX_PUSH_ID was never sent (push disabled)"
    }

    /** A push id exceeded the current maximum the client advertised. */
    @Value
    public class PushIdExceedsMax(
        val pushId: Long,
        val max: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.ID_ERROR

        override fun describe(): String = "push id $pushId exceeds the current maximum ($max)"
    }

    /** The client cancelled a server push. */
    @Value
    public class PushCancelledByClient(
        val pushId: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.REQUEST_CANCELLED

        override fun describe(): String = "server push $pushId cancelled by the client"
    }

    /** The server withdrew a push it had promised (CANCEL_PUSH). */
    @Value
    public class PushCancelledByServer(
        val pushId: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.REQUEST_CANCELLED

        override fun describe(): String = "server cancelled push $pushId"
    }

    // --- Peer-stream router — H3_REQUEST_CANCELLED ------------------------------------------------

    /**
     * A peer-initiated [streamId] said nothing for [deadline] before the router could tell what it was:
     * a bidirectional stream's WebTransport signal, or a push stream's Push ID / response HEADERS, never
     * arrived. Unlike the QPACK pumps these streams are *not* idle by design — a peer that opens a
     * stream and says nothing must not be waited on forever — so the deadline is right; what must not
     * happen is for its expiry to look like cancellation.
     *
     * A transport driver may implement a deadline as `withTimeout`, whose `TimeoutCancellationException` is a
     * `CancellationException`; a `launch` child completing with one is *cancelled, not failed*, so
     * `route()`'s per-stream catch arms would never see it and the child would vanish with a bare
     * `close()` — indistinguishable from a genuinely cancelled router, and on QUIC a send-side FIN only,
     * leaving the peer's half of the stream open. Naming it lets the router abandon the stream out loud:
     * [errorCode]
     * is `H3_REQUEST_CANCELLED`, the code RFC 9114 §4.1.1 / §4.6 gives a client for "data no longer
     * needed", sent as RESET_STREAM + STOP_SENDING; a push whose Push ID had already arrived fails its
     * awaiting [com.ditchoom.http.h3.server.Http3ServerPush.response] with this. The connection survives.
     *
     * The server has the same two shapes — the WebTransport peek on a client bidirectional stream,
     * and a request stream whose HEADERS never arrive — and abandons them the same way. §4.1.1 gives a
     * server `H3_REQUEST_CANCELLED` for a request it abandons after partial processing; for one it never
     * processed at all it prefers `H3_REQUEST_REJECTED`, a refinement this violation does not make: it
     * names a stall identically on both roles.
     */
    @Value
    public class PeerStreamDeadlineExpired(
        val streamId: Http3StreamId,
        val deadline: Duration,
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.REQUEST_CANCELLED

        override fun describe(): String =
            "peer ${if (streamId.isUnidirectional) "unidirectional" else "bidirectional"} stream ${streamId.id} " +
                "sent nothing for $deadline while this endpoint waited on it; abandoned with H3_REQUEST_CANCELLED"
    }

    // --- QPACK field section (RFC 9204 §2.2) — QPACK_DECOMPRESSION_FAILED --------------------------

    /** A QPACK encoded field section could not be decoded. */
    @Value
    public class QpackDecompressionFailed(
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.QPACK_DECOMPRESSION_FAILED

        override fun describe(): String = "QPACK field-section decode failed" + (cause?.message?.let { ": $it" } ?: "")
    }

    // --- QPACK encoder stream (RFC 9204 §4.3) — QPACK_ENCODER_STREAM_ERROR -------------------------

    /** A Set Dynamic Table Capacity instruction exceeded the advertised maximum. */
    @Value
    public class QpackSetCapacityExceedsMax(
        val requested: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR

        override fun describe(): String = "Set Dynamic Table Capacity $requested exceeds the advertised maximum"
    }

    /** An encoder-stream relative index referenced a missing (evicted/never-inserted) entry. */
    @Value
    public class QpackEncoderRelativeIndexMissing(
        val relativeIndex: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR

        override fun describe(): String = "encoder-stream relative index $relativeIndex references a missing entry"
    }

    /** An encoder-stream instruction named a static-table index out of range. */
    @Value
    public class QpackStaticNameIndexOutOfRange(
        val index: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR

        override fun describe(): String = "static name index $index out of range"
    }

    /** An inserted entry's size exceeded the dynamic table capacity. */
    @Value
    public class QpackInsertExceedsCapacity(
        val entrySize: ByteCount,
        val capacity: ByteCount,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR

        override fun describe(): String = "inserted entry (size $entrySize) exceeds table capacity $capacity"
    }

    // --- QPACK decoder stream (RFC 9204 §4.4) — QPACK_DECODER_STREAM_ERROR -------------------------

    /** An Insert Count Increment pushed the Known Received Count past the number of inserts. */
    @Value
    public class QpackInsertCountIncrementPastInserts(
        val increment: InsertCountDelta,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.QPACK_DECODER_STREAM_ERROR

        override fun describe(): String = "Insert Count Increment ${increment.value} pushes Known Received Count past inserts"
    }

    /** A Section Acknowledgment named a stream with no outstanding section. */
    @Value
    public class QpackSectionAckWithoutOutstanding(
        val streamId: Http3StreamId,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.QPACK_DECODER_STREAM_ERROR

        override fun describe(): String = "Section Acknowledgment for stream ${streamId.id} with no outstanding section"
    }

    // --- QPACK instruction stream (direction-dependent) ------------------------------------------

    /** A malformed instruction body on a QPACK [stream] (RFC 9204 §4.2). */
    @Value
    public class MalformedQpackInstruction(
        val stream: QpackStream,
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode: Long get() = stream.streamErrorCode

        override fun describe(): String = "malformed QPACK ${stream.label} instruction" + (cause?.message?.let { ": $it" } ?: "")
    }

    /**
     * A QPACK [stream]'s pump stopped on a read deadline instead of on end-of-stream.
     *
     * A peer's QPACK encoder stream is idle *by design* between header-block insertions, so a
     * caller-facing read deadline armed on it expires during ordinary silence. The pumps arm none —
     * they read with `Duration.INFINITE`, delegating liveness to the connection's idle timeout, exactly
     * as the control stream does — so this should be unreachable.
     *
     * It exists because the failure it names is otherwise **silent**: a transport driver may implement a
     * deadline as `withTimeout`, whose `TimeoutCancellationException` is a `CancellationException`, and a
     * `launch` child completing with one is treated as *cancelled, not failed*. The pump would exit, the
     * connection stay "healthy", and the decoder's dynamic table silently desync from the peer's until
     * some later HEADERS block referencing an un-inserted entry failed to decode — presenting as the
     * peer sending garbage. Naming the timeout makes that a typed connection abort instead.
     */
    @Value
    public class QpackPumpDeadlineExpired(
        val stream: QpackStream,
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode: Long get() = stream.streamErrorCode

        override fun describe(): String = "QPACK ${stream.label} stream read hit its deadline while the pump was waiting for the peer"
    }

    /** A QPACK [stream] ended in the middle of an instruction: it is closed, which RFC 9204 §4.2 makes H3_CLOSED_CRITICAL_STREAM whatever it was saying. */
    @Value
    public class QpackInstructionTruncated(
        val stream: QpackStream,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.CLOSED_CRITICAL_STREAM

        override fun describe(): String = "QPACK ${stream.label} stream ended mid-instruction"
    }

    // --- Critical stream creation (RFC 9114 §6.2 / RFC 9204 §4.2) — H3_STREAM_CREATION_ERROR ------

    /**
     * The peer opened a second [type] stream. Exactly one control stream and one of each QPACK
     * instruction stream is permitted per peer, and a second instance MUST be treated as a connection
     * error of type `H3_STREAM_CREATION_ERROR` (RFC 9114 §6.2, RFC 9204 §4.2).
     *
     * Not merely a conformance rule: each critical stream is read by its own router coroutine, and the
     * state behind it is written for a single reader. Two peer encoder streams put two coroutines into
     * `QpackDecoder.receive` concurrently, where the insert count one of them captured
     * under the table lock can be overtaken before it is reported under the acknowledgment lock.
     */
    @Value
    public class DuplicateCriticalStream(
        val type: CriticalStreamType,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.STREAM_CREATION_ERROR

        override fun describe(): String = "peer opened a second ${type.label} stream; only one per peer is permitted"
    }

    // --- Connection / WebTransport — H3_GENERAL_PROTOCOL_ERROR ------------------------------------

    /** The connection closed before the peer's SETTINGS were received. */
    public data object ConnectionClosedBeforeSettings : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.GENERAL_PROTOCOL_ERROR

        override fun describe(): String = "connection closed before the peer's SETTINGS were received"
    }

    /** A non-typed error surfaced while reading the control stream. */
    @Value
    public class ControlStreamError(
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.GENERAL_PROTOCOL_ERROR

        override fun describe(): String = "control stream error" + (cause?.message?.let { ": $it" } ?: "")
    }

    /** A non-typed error surfaced while reading a server push stream. */
    @Value
    public class PushStreamError(
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.GENERAL_PROTOCOL_ERROR

        override fun describe(): String = "push stream error" + (cause?.message?.let { ": $it" } ?: "")
    }

    /** A server's `SETTINGS_WT_ENABLED` was [value], above the 1 that draft-ietf-webtrans-http3-17 §3.1 allows. */
    @Value
    public class WebTransportEnabledOutOfRange(
        val value: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.SETTINGS_ERROR

        override fun describe(): String = "SETTINGS_WT_ENABLED was $value; only 0 and 1 are defined"
    }

    /** A WebTransport CLOSE_SESSION capsule was shorter than its 4-byte error code (draft §5). */
    public data object WebTransportCloseCapsuleTooShort : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.GENERAL_PROTOCOL_ERROR

        override fun describe(): String = "WT_CLOSE_SESSION capsule shorter than its 4-byte error code"
    }

    /**
     * A WebTransport CLOSE_SESSION capsule's Application Error Message was not valid UTF-8
     * (draft §6 requires the reason be UTF-8). Without this typed rejection the strict decoder
     * throws a raw `MalformedInputException` — an untyped parser crash.
     */
    @Value
    public class WebTransportCloseReasonNotUtf8(
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.GENERAL_PROTOCOL_ERROR

        override fun describe(): String = "WT_CLOSE_SESSION reason was not valid UTF-8"
    }

    /**
     * `WT_STREAM` (0x41) read as a frame type: draft-ietf-webtrans-http3-17 §4.3 allows it only as the first bytes of a
     * bidirectional stream, and anywhere else it is a connection error.
     */
    public data object WebTransportStreamSignalOutOfPlace : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.FRAME_UNEXPECTED

        override fun describe(): String = "WT_STREAM (0x41) as a frame type, not as the first bytes of a bidirectional stream"
    }

    /** A WebTransport stream named session [sessionId], which is not a client-initiated bidirectional stream id (§4). */
    @Value
    public class WebTransportSessionIdInvalid(
        val sessionId: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.ID_ERROR

        override fun describe(): String = "WebTransport session id $sessionId is not a client-initiated bidirectional stream id"
    }

    /**
     * A server-initiated bidirectional stream whose first varint was [firstVarInt], not WebTransport's 0x41 signal: with
     * WebTransport on that is the only use of one (RFC 9114 §6.1).
     */
    @Value
    public class ServerBidiStreamNotWebTransport(
        val firstVarInt: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.STREAM_CREATION_ERROR

        override fun describe(): String = "a server-initiated bidirectional stream began 0x${firstVarInt.toString(16)}, not WT_STREAM"
    }

    /** An HTTP Datagram ended inside, or before, its Quarter Stream ID (RFC 9297 §2.1). */
    public data object DatagramTooShort : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.DATAGRAM_ERROR

        override fun describe(): String = "an HTTP Datagram ended inside its Quarter Stream ID"
    }

    /** An HTTP Datagram named Quarter Stream ID [quarter], over 2^60-1 (RFC 9297 §2.1). */
    @Value
    public class DatagramQuarterIdTooLarge(
        val quarter: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.DATAGRAM_ERROR

        override fun describe(): String = "an HTTP Datagram named Quarter Stream ID $quarter, over 2^60-1"
    }
}

/**
 * Where a frame appeared — the context for [Http3Violation.UnexpectedFrame] and
 * [Http3Violation.StreamEndedBeforeHeaders]. The [label] is a trailing clause that reads naturally after
 * both "unexpected frame type 0xNN …" and "stream ended …".
 */
public enum class Http3FrameContext(
    public val label: String,
) {
    CONTROL_STREAM("on the control stream"),
    BEFORE_RESPONSE_HEADERS("before the response HEADERS"),
    BEFORE_CONNECT_RESPONSE_HEADERS("before the CONNECT response HEADERS"),
    BEFORE_REQUEST_HEADERS("before the request HEADERS"),
    RESPONSE_BODY("in the response body"),
    REQUEST_HEAD("as the request's first frame, expected HEADERS"),
    REQUEST_BODY("in the request body"),
    PUSH_STREAM("on a push stream"),
    MESSAGE_STREAM("on a request or response stream"),
    WEBTRANSPORT_CONNECT_STREAM("on an established WebTransport session's CONNECT stream"),
}

/** A QPACK unidirectional instruction stream (RFC 9204 §4.2) and its critical-stream error code. */
public enum class QpackStream(
    public val label: String,
    public val streamErrorCode: Long,
) {
    ENCODER("encoder", Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR),
    DECODER("decoder", Http3ErrorCode.QPACK_DECODER_STREAM_ERROR),
}

/** The wire frame-type code of any [Http3Frame] (the modeled variant's type, or [Http3Frame.Unknown.type]). */
@InternalHttpApi
public val Http3Frame.wireType: Long
    get() =
        when (this) {
            is Http3Frame.Data -> Http3FrameType.DATA
            is Http3Frame.Headers -> Http3FrameType.HEADERS
            is Http3Frame.Settings -> Http3FrameType.SETTINGS
            is Http3Frame.GoAway -> Http3FrameType.GOAWAY
            is Http3Frame.MaxPushId -> Http3FrameType.MAX_PUSH_ID
            is Http3Frame.CancelPush -> Http3FrameType.CANCEL_PUSH
            is Http3Frame.PushPromise -> Http3FrameType.PUSH_PROMISE
            is Http3Frame.PriorityUpdateRequest -> Http3FrameType.PRIORITY_UPDATE_REQUEST
            is Http3Frame.PriorityUpdatePush -> Http3FrameType.PRIORITY_UPDATE_PUSH
            is Http3Frame.Unknown -> type
        }

/**
 * Raised when an HTTP/3 stream can't be processed — a frame that can't be reassembled (truncated at FIN,
 * peer reset) or a protocol violation detected while routing/reading frames. The [violation] is the typed
 * reason (see [Http3Violation]); [errorCode] is the RFC 9114 §8.1 / RFC 9204 §8.3 code the endpoint would
 * use to abort the connection or stream, derived from the violation. [cause] preserves an underlying
 * buffer/codec failure where one wrapped into the violation.
 */
public class Http3StreamException(
    public val violation: Http3Violation,
) : Exception(violation.describe(), violation.causeOrNull()) {
    public val errorCode: Long get() = violation.errorCode
}

/**
 * Whether [e], thrown while decoding what the peer sent, is the bytes' fault: a codec's [DecodeException], text that is
 * not UTF-8 ([MalformedTextException]), a read past the bytes' end ([BufferUnderflowException]), or a violation already
 * named ([Http3StreamException]). Anything else is a bug on our side: rethrown as it is, never reported as the peer's.
 */
@InternalHttpApi
public fun isMalformedInput(e: Throwable): Boolean =
    e is DecodeException || e is MalformedTextException || e is BufferUnderflowException || e is Http3StreamException

/** The underlying buffer/codec failure a cause-bearing violation wrapped, chained into the exception. */
private fun Http3Violation.causeOrNull(): Throwable? =
    when (this) {
        is Http3Violation.MalformedFrame -> cause
        is Http3Violation.QpackDecompressionFailed -> cause
        is Http3Violation.MalformedQpackInstruction -> cause
        is Http3Violation.QpackPumpDeadlineExpired -> cause
        is Http3Violation.PeerStreamDeadlineExpired -> cause
        is Http3Violation.WebTransportCloseReasonNotUtf8 -> cause
        is Http3Violation.ControlStreamError -> cause
        is Http3Violation.PushStreamError -> cause
        else -> null
    }
