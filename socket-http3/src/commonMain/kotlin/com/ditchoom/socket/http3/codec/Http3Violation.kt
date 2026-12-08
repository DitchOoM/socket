package com.ditchoom.socket.http3.codec

import kotlin.time.Duration

/**
 * A typed HTTP/3 (RFC 9114 §8.1) / QPACK (RFC 9204 §8.3) protocol violation. This is the reason an
 * [Http3StreamException] is raised — every distinct violation is its own variant carrying its structured
 * context (push ids, setting/frame type codes, an underlying buffer cause, …) rather than a hand-written
 * message string. The RFC application [errorCode] an endpoint puts on the wire is *derived* from the
 * variant, and [describe] renders the human-readable diagnostic from the typed fields. Errors stay typed,
 * never stringly — mirroring the transport layer's sealed error convention.
 */
sealed interface Http3Violation {
    /** The RFC 9114 §8.1 / RFC 9204 §8.3 application error code for a CONNECTION_CLOSE or stream reset. */
    val errorCode: Long

    /** A human-readable diagnostic built from this violation's typed fields (used as the exception message). */
    fun describe(): String

    // --- Frame layer (RFC 9114 §7.1) — H3_FRAME_ERROR ---------------------------------------------

    /** A frame could not be decoded (truncated/oversized payload, bad varint, non-UTF-8 octet, …). */
    data class MalformedFrame(
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.FRAME_ERROR

        override fun describe() = "malformed HTTP/3 frame" + (cause?.message?.let { ": $it" } ?: "")
    }

    /** A frame whose total size (type + length + body) exceeds the Int-addressable range (§7.1). */
    data object FrameSizeExceedsAddressableRange : Http3Violation {
        override val errorCode get() = Http3ErrorCode.FRAME_ERROR

        override fun describe() = "HTTP/3 frame size exceeds the addressable range"
    }

    /** A frame of [declaredBytes], more than the [boundBytes] a frame is received in (RFC 9114 §10.5). */
    data class FrameOverReadBound(
        val declaredBytes: Long,
        val boundBytes: Int,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.EXCESSIVE_LOAD

        override fun describe() = "HTTP/3 frame of $declaredBytes bytes, more than the $boundBytes a frame is received in"
    }

    /** The stream ended mid-frame, leaving [trailingBytes] that don't form a whole frame. */
    data class FrameTruncatedAtEnd(
        val trailingBytes: Int,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.FRAME_ERROR

        override fun describe() = "stream ended mid-frame: $trailingBytes trailing byte(s)"
    }

    /** The stream ended before a complete QUIC varint (a uni stream-type prefix or WT signal). */
    data object VarIntTruncatedAtEnd : Http3Violation {
        override val errorCode get() = Http3ErrorCode.FRAME_ERROR

        override fun describe() = "stream ended before a complete varint"
    }

    // --- Stream reset — H3_GENERAL_PROTOCOL_ERROR -------------------------------------------------

    /** The peer reset the stream with [code] while it was being read. */
    data class StreamResetByPeer(
        val code: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.GENERAL_PROTOCOL_ERROR

        override fun describe() = "stream was reset by the peer"
    }

    // --- Invalid frame in context (RFC 9114 §4.1 / §7.1 / §7.2) — H3_FRAME_UNEXPECTED -------------

    /** A reserved HTTP/2 frame type (§11.2.1) — PRIORITY/PING/WINDOW_UPDATE/CONTINUATION — was received. */
    data class ReservedHttp2Frame(
        val type: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.FRAME_UNEXPECTED

        override fun describe() = "reserved HTTP/2 frame type 0x${type.toString(16)} received"
    }

    /** A second SETTINGS frame on the control stream (SETTINGS may appear once, §7.2.4). */
    data object SecondSettingsFrame : Http3Violation {
        override val errorCode get() = Http3ErrorCode.FRAME_UNEXPECTED

        override fun describe() = "a second SETTINGS frame on the control stream"
    }

    /** A server sent MAX_PUSH_ID, which is client→server only (§7.2.7). */
    data object MaxPushIdFromServer : Http3Violation {
        override val errorCode get() = Http3ErrorCode.FRAME_UNEXPECTED

        override fun describe() = "MAX_PUSH_ID received from the server"
    }

    /** A PUSH_PROMISE on the control stream — it is a request-stream frame (§7.2.5). */
    data object PushPromiseOnControlStream : Http3Violation {
        override val errorCode get() = Http3ErrorCode.FRAME_UNEXPECTED

        override fun describe() = "PUSH_PROMISE on the control stream"
    }

    /** A frame of type [frameType] appeared where it is not permitted ([context]). */
    data class UnexpectedFrame(
        val frameType: Long,
        val context: Http3FrameContext,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.FRAME_UNEXPECTED

        override fun describe() = "unexpected frame type 0x${frameType.toString(16)} ${context.label}"
    }

    // --- Incomplete message (RFC 9114 §4.1) — H3_REQUEST_INCOMPLETE -------------------------------

    /** A request/response/CONNECT stream ended before its HEADERS frame ([context]). */
    data class StreamEndedBeforeHeaders(
        val context: Http3FrameContext,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.REQUEST_INCOMPLETE

        override fun describe() = "stream ended ${context.label}"
    }

    // --- Malformed message (RFC 9114 §4.1.2 / §4.3) — H3_MESSAGE_ERROR ----------------------------

    /** A response field section had no `:status` pseudo-header. */
    data object StatusPseudoHeaderMissing : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe() = "response HEADERS missing the :status pseudo-header"
    }

    /** The `:status` pseudo-header value [raw] was not a number. */
    data class StatusNotNumeric(
        val raw: String,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe() = "response :status was not a number: \"$raw\""
    }

    /** A required pseudo-header [name] was absent ([inPushPromise] distinguishes request vs PUSH_PROMISE). */
    data class MissingPseudoHeader(
        val name: String,
        val inPushPromise: Boolean,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe() = "${if (inPushPromise) "PUSH_PROMISE" else "request HEADERS"} missing the $name pseudo-header"
    }

    /** A field name [name] with an upper-case letter: HTTP/3 field names are lower case on the wire (§4.2). */
    data class FieldNameNotLowercase(
        val name: String,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe() = "field name \"$name\" is not lower case"
    }

    /** A field name [name] that is not an HTTP token (empty, or with a character outside RFC 9110 §5.6.2's `tchar`): an intermediary cannot translate it to HTTP/1.1 (§10.3). */
    data class InvalidFieldName(
        val name: String,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe() = "field name \"$name\" is not a valid HTTP field name"
    }

    /** What is wrong with a field value (RFC 9114 §10.3, RFC 9110 §5.5). */
    enum class FieldValueFault {
        /** A character outside `field-content`: NUL, CR, LF or another control character. */
        ForbiddenCharacter,

        /** A space or tab at the start or end of the value. */
        EdgeWhitespace,
    }

    /** The value of field [name] holds a [fault]: sent on, it could split a request or response behind an HTTP/1.1 hop (§10.3). */
    data class InvalidFieldValue(
        val name: String,
        val fault: FieldValueFault,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe() = "value of field \"$name\" has a $fault"
    }

    /** The pseudo-header [name] is empty where §4.3.1 forbids it (`:path` of an http or https request). */
    data class EmptyPseudoHeader(
        val name: String,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe() = "pseudo-header $name is empty"
    }

    /** A connection-specific field [name] (§4.2: connection, keep-alive, proxy-connection, transfer-encoding, upgrade, a te other than trailers). */
    data class ConnectionSpecificField(
        val name: String,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe() = "connection-specific field \"$name\" in an HTTP/3 message"
    }

    /** The pseudo-header [name] appeared more than once (§4.3). */
    data class DuplicatePseudoHeader(
        val name: String,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe() = "pseudo-header $name appears more than once"
    }

    /** The pseudo-header [name] came after a regular field (§4.3: pseudo-headers precede every regular field). */
    data class PseudoHeaderAfterRegularField(
        val name: String,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe() = "pseudo-header $name after a regular field"
    }

    /** The pseudo-header [name] is unknown, or not allowed in this kind of message (§4.3: a request's in a response, any in a trailer section, `:scheme`/`:path` of a CONNECT). */
    data class UnexpectedPseudoHeader(
        val name: String,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe() = "pseudo-header $name is not allowed here"
    }

    /** A `content-length` value [raw] that is not a non-negative integer, or values that differ (RFC 9110 §8.6). */
    data class InvalidContentLength(
        val raw: String,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe() = "invalid content-length: \"$raw\""
    }

    /** The content ended with [received] bytes, or went past them, where `content-length` declared [declared] (§4.1.2). */
    data class ContentLengthMismatch(
        val declared: Long,
        val received: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe() = "content-length declared $declared bytes, the content has $received"
    }

    /** A field section decoded to more than [limitBytes] (§4.2.2: names + values + 32 per field). */
    data class FieldSectionTooLarge(
        val limitBytes: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe() = "field section larger than $limitBytes bytes"
    }

    /** A field section of [sizeBytes] we would send, more than the [limitBytes] the peer advertised in SETTINGS_MAX_FIELD_SECTION_SIZE. Nothing was sent. */
    data class FieldSectionExceedsPeerLimit(
        val sizeBytes: Long,
        val limitBytes: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe() = "field section of $sizeBytes bytes, more than the peer's limit of $limitBytes"
    }

    /** More than the [limit] streams we advertised in SETTINGS_QPACK_BLOCKED_STREAMS waited on the encoder stream at once (RFC 9204 §2.1.2). */
    data class QpackBlockedStreamsExceeded(
        val limit: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.QPACK_DECOMPRESSION_FAILED

        override fun describe() = "more than $limit streams blocked on the QPACK encoder stream"
    }

    // --- SETTINGS (RFC 9114 §7.2.4.1) — H3_SETTINGS_ERROR -----------------------------------------

    /** A reserved HTTP/2 setting identifier (§11.2.2) was received. */
    data class ReservedHttp2Setting(
        val identifier: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.SETTINGS_ERROR

        override fun describe() = "reserved HTTP/2 setting identifier 0x${identifier.toString(16)} in SETTINGS"
    }

    /** A setting identifier appeared more than once in the SETTINGS frame. */
    data class DuplicateSetting(
        val identifier: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.SETTINGS_ERROR

        override fun describe() = "duplicate setting identifier 0x${identifier.toString(16)} in SETTINGS"
    }

    // --- Control stream (RFC 9114 §6.2.1) — H3_MISSING_SETTINGS / H3_CLOSED_CRITICAL_STREAM -------

    /** The control stream's first frame (type [frameType]) was not SETTINGS. */
    data class FirstControlFrameNotSettings(
        val frameType: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.MISSING_SETTINGS

        override fun describe() = "control stream's first frame was type 0x${frameType.toString(16)}, expected SETTINGS"
    }

    /** The peer's control stream ended before delivering SETTINGS (a critical stream closed). */
    data object ControlStreamEndedBeforeSettings : Http3Violation {
        override val errorCode get() = Http3ErrorCode.CLOSED_CRITICAL_STREAM

        override fun describe() = "peer control stream ended before SETTINGS"
    }

    /** A QPACK encoder/decoder stream (a critical stream) was reset by the peer with [code] (RFC 9204 §4.2). */
    data class QpackStreamReset(
        val code: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.CLOSED_CRITICAL_STREAM

        override fun describe() = "QPACK stream was reset by the peer"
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
     * stream is what keeps our [QpackDecoder]'s dynamic table equal to the peer's encoder table, and the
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
    data class ClosedCriticalStream(
        val type: CriticalStreamType,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.CLOSED_CRITICAL_STREAM

        override fun describe() = "peer closed its ${type.label} stream, which must stay open for the life of the connection"
    }

    // --- Push (RFC 9114 §4.6 / §7.2.7) — H3_ID_ERROR / H3_REQUEST_CANCELLED -----------------------

    /** A server push arrived though MAX_PUSH_ID was never sent (push disabled). */
    data object PushDisabled : Http3Violation {
        override val errorCode get() = Http3ErrorCode.ID_ERROR

        override fun describe() = "received a push but MAX_PUSH_ID was never sent (push disabled)"
    }

    /** A MAX_PUSH_ID of [requested] after one of [previous]: it cannot reduce the maximum (§7.2.7). */
    data class MaxPushIdDecreased(
        val previous: Long,
        val requested: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.ID_ERROR

        override fun describe() = "MAX_PUSH_ID $requested is below the $previous received before it"
    }

    /** A GOAWAY of [requested] after one of [previous]: the identifier never goes up (§5.2). */
    data class GoawayIncreased(
        val previous: Long,
        val requested: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.ID_ERROR

        override fun describe() = "GOAWAY $requested is above the $previous sent before it"
    }

    /** A CANCEL_PUSH for [pushId], which no PUSH_PROMISE of this server has mentioned (§7.2.3). */
    data class CancelPushNotPromised(
        val pushId: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.ID_ERROR

        override fun describe() = "CANCEL_PUSH for push id $pushId, which no PUSH_PROMISE has mentioned"
    }

    /** A client opened a push stream: only a server does (§6.2.2). */
    data object PushStreamFromClient : Http3Violation {
        override val errorCode get() = Http3ErrorCode.STREAM_CREATION_ERROR

        override fun describe() = "a client opened a push stream"
    }

    /** A push id exceeded the current maximum the client advertised. */
    data class PushIdExceedsMax(
        val pushId: Long,
        val max: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.ID_ERROR

        override fun describe() = "push id $pushId exceeds the current maximum ($max)"
    }

    /** The client cancelled a server push. */
    data class PushCancelledByClient(
        val pushId: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.REQUEST_CANCELLED

        override fun describe() = "server push $pushId cancelled by the client"
    }

    /** The server withdrew a push it had promised (CANCEL_PUSH). */
    data class PushCancelledByServer(
        val pushId: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.REQUEST_CANCELLED

        override fun describe() = "server cancelled push $pushId"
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
     * awaiting [com.ditchoom.socket.http3.Http3ServerPush.response] with this. The connection survives.
     *
     * The server has the same two shapes — the WebTransport peek on a client bidirectional stream,
     * and a request stream whose HEADERS never arrive — and abandons them the same way. §4.1.1 gives a
     * server `H3_REQUEST_CANCELLED` for a request it abandons after partial processing; for one it never
     * processed at all it prefers `H3_REQUEST_REJECTED`, a refinement this violation does not make: it
     * names a stall identically on both roles.
     */
    data class PeerStreamDeadlineExpired(
        val streamId: Http3StreamId,
        val deadline: Duration,
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.REQUEST_CANCELLED

        override fun describe() =
            "peer ${if (streamId.isUnidirectional) "unidirectional" else "bidirectional"} stream ${streamId.id} " +
                "sent nothing for $deadline while this endpoint waited on it; abandoned with H3_REQUEST_CANCELLED"
    }

    // --- QPACK field section (RFC 9204 §2.2) — QPACK_DECOMPRESSION_FAILED --------------------------

    /** A QPACK encoded field section could not be decoded. */
    data class QpackDecompressionFailed(
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.QPACK_DECOMPRESSION_FAILED

        override fun describe() = "QPACK field-section decode failed" + (cause?.message?.let { ": $it" } ?: "")
    }

    // --- QPACK encoder stream (RFC 9204 §4.3) — QPACK_ENCODER_STREAM_ERROR -------------------------

    /** A Set Dynamic Table Capacity instruction exceeded the advertised maximum. */
    data class QpackSetCapacityExceedsMax(
        val requested: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR

        override fun describe() = "Set Dynamic Table Capacity $requested exceeds the advertised maximum"
    }

    /** An encoder-stream relative index referenced a missing (evicted/never-inserted) entry. */
    data class QpackEncoderRelativeIndexMissing(
        val relativeIndex: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR

        override fun describe() = "encoder-stream relative index $relativeIndex references a missing entry"
    }

    /** An encoder-stream instruction named a static-table index out of range. */
    data class QpackStaticNameIndexOutOfRange(
        val index: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR

        override fun describe() = "static name index $index out of range"
    }

    /** An inserted entry's size exceeded the dynamic table capacity. */
    data class QpackInsertExceedsCapacity(
        val entrySize: Long,
        val capacity: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR

        override fun describe() = "inserted entry (size $entrySize) exceeds table capacity $capacity"
    }

    // --- QPACK decoder stream (RFC 9204 §4.4) — QPACK_DECODER_STREAM_ERROR -------------------------

    /** An Insert Count Increment pushed the Known Received Count past the number of inserts. */
    data class QpackInsertCountIncrementPastInserts(
        val increment: InsertCountDelta,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.QPACK_DECODER_STREAM_ERROR

        override fun describe() = "Insert Count Increment ${increment.value} pushes Known Received Count past inserts"
    }

    /** A Section Acknowledgment named a stream with no outstanding section. */
    data class QpackSectionAckWithoutOutstanding(
        val streamId: Http3StreamId,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.QPACK_DECODER_STREAM_ERROR

        override fun describe() = "Section Acknowledgment for stream ${streamId.id} with no outstanding section"
    }

    // --- QPACK instruction stream (direction-dependent) ------------------------------------------

    /** A malformed instruction body on a QPACK [stream] (RFC 9204 §4.2). */
    data class MalformedQpackInstruction(
        val stream: QpackStream,
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode get() = stream.streamErrorCode

        override fun describe() = "malformed QPACK ${stream.label} instruction" + (cause?.message?.let { ": $it" } ?: "")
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
    data class QpackPumpDeadlineExpired(
        val stream: QpackStream,
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode get() = stream.streamErrorCode

        override fun describe() = "QPACK ${stream.label} stream read hit its deadline while the pump was waiting for the peer"
    }

    /** A QPACK [stream] ended in the middle of an instruction: it is closed, which RFC 9204 §4.2 makes H3_CLOSED_CRITICAL_STREAM whatever it was saying. */
    data class QpackInstructionTruncated(
        val stream: QpackStream,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.CLOSED_CRITICAL_STREAM

        override fun describe() = "QPACK ${stream.label} stream ended mid-instruction"
    }

    // --- Critical stream creation (RFC 9114 §6.2 / RFC 9204 §4.2) — H3_STREAM_CREATION_ERROR ------

    /**
     * The peer opened a second [type] stream. Exactly one control stream and one of each QPACK
     * instruction stream is permitted per peer, and a second instance MUST be treated as a connection
     * error of type `H3_STREAM_CREATION_ERROR` (RFC 9114 §6.2, RFC 9204 §4.2).
     *
     * Not merely a conformance rule: each critical stream is read by its own router coroutine, and the
     * state behind it is written for a single reader. Two peer encoder streams put two coroutines into
     * `QpackDecoder.applyEncoderInstruction` concurrently, where the insert count one of them captured
     * under the table lock can be overtaken before it is reported under the acknowledgment lock.
     */
    data class DuplicateCriticalStream(
        val type: CriticalStreamType,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.STREAM_CREATION_ERROR

        override fun describe() = "peer opened a second ${type.label} stream; only one per peer is permitted"
    }

    // --- Connection / WebTransport — H3_GENERAL_PROTOCOL_ERROR ------------------------------------

    /** The connection closed before the peer's SETTINGS were received. */
    data object ConnectionClosedBeforeSettings : Http3Violation {
        override val errorCode get() = Http3ErrorCode.GENERAL_PROTOCOL_ERROR

        override fun describe() = "connection closed before the peer's SETTINGS were received"
    }

    /** A non-typed error surfaced while reading the control stream. */
    data class ControlStreamError(
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.GENERAL_PROTOCOL_ERROR

        override fun describe() = "control stream error" + (cause?.message?.let { ": $it" } ?: "")
    }

    /** A non-typed error surfaced while reading a server push stream. */
    data class PushStreamError(
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.GENERAL_PROTOCOL_ERROR

        override fun describe() = "push stream error" + (cause?.message?.let { ": $it" } ?: "")
    }

    /** A server's `SETTINGS_WT_ENABLED` was [value], above the 1 that draft-ietf-webtrans-http3-17 §3.1 allows. */
    data class WebTransportEnabledOutOfRange(
        val value: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.SETTINGS_ERROR

        override fun describe() = "SETTINGS_WT_ENABLED was $value; only 0 and 1 are defined"
    }

    /** A WebTransport CLOSE_SESSION capsule was shorter than its 4-byte error code (draft §5). */
    data object WebTransportCloseCapsuleTooShort : Http3Violation {
        override val errorCode get() = Http3ErrorCode.GENERAL_PROTOCOL_ERROR

        override fun describe() = "WT_CLOSE_SESSION capsule shorter than its 4-byte error code"
    }

    /**
     * A WebTransport CLOSE_SESSION capsule's Application Error Message was not valid UTF-8
     * (draft §6 requires the reason be UTF-8). Without this typed rejection the strict decoder
     * throws a raw `MalformedInputException` — an untyped parser crash.
     */
    data class WebTransportCloseReasonNotUtf8(
        val cause: Throwable? = null,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.GENERAL_PROTOCOL_ERROR

        override fun describe() = "WT_CLOSE_SESSION reason was not valid UTF-8"
    }

    /**
     * `WT_STREAM` (0x41) read as a frame type: draft-ietf-webtrans-http3-17 §4.3 allows it only as the first bytes of a
     * bidirectional stream, and anywhere else it is a connection error.
     */
    data object WebTransportStreamSignalOutOfPlace : Http3Violation {
        override val errorCode get() = Http3ErrorCode.FRAME_UNEXPECTED

        override fun describe() = "WT_STREAM (0x41) as a frame type, not as the first bytes of a bidirectional stream"
    }

    /** A WebTransport stream named session [sessionId], which is not a client-initiated bidirectional stream id (§4). */
    data class WebTransportSessionIdInvalid(
        val sessionId: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.ID_ERROR

        override fun describe() = "WebTransport session id $sessionId is not a client-initiated bidirectional stream id"
    }

    /**
     * A server-initiated bidirectional stream whose first varint was [firstVarInt], not WebTransport's 0x41 signal: with
     * WebTransport on that is the only use of one (RFC 9114 §6.1).
     */
    data class ServerBidiStreamNotWebTransport(
        val firstVarInt: Long,
    ) : Http3Violation {
        override val errorCode get() = Http3ErrorCode.STREAM_CREATION_ERROR

        override fun describe() = "a server-initiated bidirectional stream began 0x${firstVarInt.toString(16)}, not WT_STREAM"
    }
}

/**
 * Where a frame appeared — the context for [Http3Violation.UnexpectedFrame] and
 * [Http3Violation.StreamEndedBeforeHeaders]. The [label] is a trailing clause that reads naturally after
 * both "unexpected frame type 0xNN …" and "stream ended …".
 */
enum class Http3FrameContext(
    val label: String,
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
}

/** A QPACK unidirectional instruction stream (RFC 9204 §4.2) and its critical-stream error code. */
enum class QpackStream(
    val label: String,
    val streamErrorCode: Long,
) {
    ENCODER("encoder", Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR),
    DECODER("decoder", Http3ErrorCode.QPACK_DECODER_STREAM_ERROR),
}

/** The wire frame-type code of any [Http3Frame] (the modeled variant's type, or [Http3Frame.Unknown.type]). */
internal val Http3Frame.wireType: Long
    get() =
        when (this) {
            is Http3Frame.Data -> Http3FrameType.DATA
            is Http3Frame.Headers -> Http3FrameType.HEADERS
            is Http3Frame.Settings -> Http3FrameType.SETTINGS
            is Http3Frame.GoAway -> Http3FrameType.GOAWAY
            is Http3Frame.MaxPushId -> Http3FrameType.MAX_PUSH_ID
            is Http3Frame.CancelPush -> Http3FrameType.CANCEL_PUSH
            is Http3Frame.PushPromise -> Http3FrameType.PUSH_PROMISE
            is Http3Frame.Unknown -> type
        }

/**
 * Raised when an HTTP/3 stream can't be processed — a frame that can't be reassembled (truncated at FIN,
 * peer reset) or a protocol violation detected while routing/reading frames. The [violation] is the typed
 * reason (see [Http3Violation]); [errorCode] is the RFC 9114 §8.1 / RFC 9204 §8.3 code the endpoint would
 * use to abort the connection or stream, derived from the violation. [cause] preserves an underlying
 * buffer/codec failure where one wrapped into the violation.
 */
class Http3StreamException(
    val violation: Http3Violation,
) : Exception(violation.describe(), violation.causeOrNull()) {
    val errorCode: Long get() = violation.errorCode
}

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
