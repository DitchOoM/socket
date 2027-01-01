package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferUnderflowException
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MalformedTextException
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.http.BadMessage
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.Value
import kotlin.time.Duration

/**
 * A typed HTTP/3 (RFC 9114) / QPACK (RFC 9204) protocol violation. This is the reason an [Http3StreamException] is raised:
 * every distinct violation is its own type carrying its structured context (setting/frame type codes, an underlying buffer
 * cause, ...) rather than a hand-written message string. Errors stay typed, never stringly.
 *
 * Layered as HTTP/1.1's and HTTP/2's violations are, protocol then category then rule: `Http3Violation`, a group such as
 * [Frame], [Fields] or [Qpack], the rule (`Http3/Fields/InvalidFieldName`, the [path]). A `when` over the groups, or over every
 * rule of one, needs no `else`. Every rule carries the [code] the endpoint puts on the wire (an [H3Code], named, never a bare
 * number) and the [spec] place in the RFC that defines the rule; the [path] is a constant written out, never read from the
 * class name, which a shrinker shortens. The [code] is what the endpoint puts on the wire when it ends the stream or the connection
 * for the rule, with two exceptions that send nothing: [Message.StreamEndedBeforeHeaders] on a client (the server ended a stream
 * without a response: the client ends the exchange as truncated, and no code is sent) and [Fields.FieldSectionExceedsPeerLimit]
 * (raised before a field section is sent, so the stream is never opened). The code is then the one a peer would be sent for it.
 *
 * The rules a message can break that every HTTP version breaks the same way are also a [com.ditchoom.http.BadMessage]
 * ([com.ditchoom.http.BadMessage.Header], `Host`, `Length`, `Status`): one `is` for all three versions. In a `when` with both
 * parents the first match wins.
 *
 * Not rules of the peer, and so in no group, are the five that say how a stream or the connection ended: [StreamResetByPeer],
 * [PeerStreamDeadlineExpired], [QpackPumpDeadlineExpired], [ConnectionClosedBeforeSettings] and [ControlStreamError].
 */
@ExperimentalHttpApi
public sealed class Http3Violation(
    override val code: H3Code,
    override val spec: SpecRef,
    override val path: String,
) : End.Violated {
    /** The RFC 9114 section 8.1 / RFC 9204 section 6 application error code for a CONNECTION_CLOSE or stream reset: the number of [code]. */
    public val errorCode: Long get() = code.wire

    /** A human-readable diagnostic built from this violation's typed fields (used as the exception message). */
    public abstract fun describe(): String

    override val at: FrameKind get() = FrameKind.None

    override val evidence: Evidence get() = Evidence.None

    /** A frame by itself: its layout, its size, where its stream ended (RFC 9114 section 7.1), `H3_FRAME_ERROR`. */
    public sealed class Frame(
        code: H3Code,
        section: String,
        path: String,
    ) : Http3Violation(code, SpecRef(section), path) {
        /** A frame could not be decoded (truncated/oversized payload, bad varint, non-UTF-8 octet, …). */
        @Value
        public class MalformedFrame(
            public val cause: Throwable? = null,
        ) : Frame(H3Code.FrameError, "RFC 9114 section 7.1", "Http3/Frame/MalformedFrame") {
            override fun describe(): String = "malformed HTTP/3 frame" + (cause?.message?.let { ": $it" } ?: "")
        }

        /** A frame whose total size (type + length + body) exceeds the Int-addressable range (§7.1). */
        public data object FrameSizeExceedsAddressableRange : Frame(
            H3Code.FrameError,
            "RFC 9114 section 7.1",
            "Http3/Frame/FrameSizeExceedsAddressableRange",
        ) {
            override fun describe(): String = "HTTP/3 frame size exceeds the addressable range"
        }

        /** The stream ended mid-frame, leaving [trailingBytes] that don't form a whole frame. */
        @Value
        public class FrameTruncatedAtEnd(
            public val trailingBytes: ByteCount,
        ) : Frame(H3Code.FrameError, "RFC 9114 section 7.1", "Http3/Frame/FrameTruncatedAtEnd") {
            override fun describe(): String = "stream ended mid-frame: $trailingBytes trailing byte(s)"
        }

        /** The stream ended before a complete QUIC varint (a uni stream-type prefix or WT signal). */
        public data object VarIntTruncatedAtEnd : Frame(H3Code.FrameError, "RFC 9114 section 6.2", "Http3/Frame/VarIntTruncatedAtEnd") {
            override fun describe(): String = "stream ended before a complete varint"
        }
    }

    /** A frame in a place it may not be: a second SETTINGS, a request frame on the control stream, a frame HTTP/3 reserved from HTTP/2 (RFC 9114 section 7.2), `H3_FRAME_UNEXPECTED`. */
    public sealed class Placement(
        code: H3Code,
        section: String,
        path: String,
    ) : Http3Violation(code, SpecRef(section), path) {
        /** A reserved HTTP/2 frame type (§11.2.1) — PRIORITY/PING/WINDOW_UPDATE/CONTINUATION — was received. */
        @Value
        public class ReservedHttp2Frame(
            public val type: Long,
        ) : Placement(H3Code.FrameUnexpected, "RFC 9114 section 7.2.8", "Http3/Placement/ReservedHttp2Frame") {
            override fun describe(): String = "reserved HTTP/2 frame type 0x${type.toString(16)} received"
        }

        /** A second SETTINGS frame on the control stream (SETTINGS may appear once, §7.2.4). */
        public data object SecondSettingsFrame : Placement(
            H3Code.FrameUnexpected,
            "RFC 9114 section 7.2.4",
            "Http3/Placement/SecondSettingsFrame",
        ) {
            override fun describe(): String = "a second SETTINGS frame on the control stream"
        }

        /** A server sent PRIORITY_UPDATE, which only a client sends (RFC 9218 §7.1). */
        public data object PriorityUpdateFromServer : Placement(
            H3Code.FrameUnexpected,
            "RFC 9218 section 7.2",
            "Http3/Placement/PriorityUpdateFromServer",
        ) {
            override fun describe(): String = "PRIORITY_UPDATE received from the server"
        }

        /** A server sent MAX_PUSH_ID, which is client→server only (§7.2.7). */
        public data object MaxPushIdFromServer : Placement(
            H3Code.FrameUnexpected,
            "RFC 9114 section 7.2.7",
            "Http3/Placement/MaxPushIdFromServer",
        ) {
            override fun describe(): String = "MAX_PUSH_ID received from the server"
        }

        /** A PUSH_PROMISE on the control stream — it is a request-stream frame (§7.2.5). */
        public data object PushPromiseOnControlStream : Placement(
            H3Code.FrameUnexpected,
            "RFC 9114 section 7.2.5",
            "Http3/Placement/PushPromiseOnControlStream",
        ) {
            override fun describe(): String = "PUSH_PROMISE on the control stream"
        }

        /** A frame of type [frameType] appeared where it is not permitted ([context]). */
        @Value
        public class UnexpectedFrame(
            public val frameType: Long,
            public val context: Http3FrameContext,
        ) : Placement(H3Code.FrameUnexpected, "RFC 9114 section 4.1", "Http3/Placement/UnexpectedFrame") {
            override fun describe(): String = "unexpected frame type 0x${frameType.toString(16)} ${context.label}"
        }
    }

    /** The control stream's SETTINGS (RFC 9114 section 7.2.4): one first, each setting once, none of the reserved ones. */
    public sealed class Settings(
        code: H3Code,
        section: String,
        path: String,
    ) : Http3Violation(code, SpecRef(section), path) {
        /** A reserved HTTP/2 setting identifier (§11.2.2) was received. */
        @Value
        public class ReservedHttp2Setting(
            public val identifier: Long,
        ) : Settings(H3Code.SettingsError, "RFC 9114 section 7.2.4.1", "Http3/Settings/ReservedHttp2Setting") {
            override fun describe(): String = "reserved HTTP/2 setting identifier 0x${identifier.toString(16)} in SETTINGS"
        }

        /** A setting identifier appeared more than once in the SETTINGS frame. */
        @Value
        public class DuplicateSetting(
            public val identifier: Long,
        ) : Settings(H3Code.SettingsError, "RFC 9114 section 7.2.4", "Http3/Settings/DuplicateSetting") {
            override fun describe(): String = "duplicate setting identifier 0x${identifier.toString(16)} in SETTINGS"
        }

        /** The control stream's first frame (type [frameType]) was not SETTINGS. */
        @Value
        public class FirstControlFrameNotSettings(
            public val frameType: Long,
        ) : Settings(H3Code.MissingSettings, "RFC 9114 section 6.2.1", "Http3/Settings/FirstControlFrameNotSettings") {
            override fun describe(): String = "control stream's first frame was type 0x${frameType.toString(16)}, expected SETTINGS"
        }
    }

    /** The fields of a message, as a field section carries them (RFC 9114 section 4.2): names, values, fields that belong to a connection, the size of the section. */
    public sealed class Fields(
        code: H3Code,
        section: String,
        path: String,
    ) : Http3Violation(code, SpecRef(section), path) {
        /** A field name [name] with an upper-case letter: HTTP/3 field names are lower case on the wire (§4.2). */
        @Value
        public class FieldNameNotLowercase(
            public val name: String,
        ) : Fields(H3Code.MessageError, "RFC 9114 section 4.2", "Http3/Fields/FieldNameNotLowercase"),
            BadMessage.Header {
            override fun describe(): String = "field name \"$name\" is not lower case"
        }

        /** A field name [name] that is not an HTTP token (empty, or with a character outside RFC 9110 §5.6.2's `tchar`): an intermediary cannot translate it to HTTP/1.1 (§10.3). */
        @Value
        public class InvalidFieldName(
            public val name: String,
        ) : Fields(H3Code.MessageError, "RFC 9114 section 4.1.2", "Http3/Fields/InvalidFieldName"),
            BadMessage.Header {
            override fun describe(): String = "field name \"$name\" is not a valid HTTP field name"
        }

        /** What is wrong with a field value (RFC 9114 §10.3, RFC 9110 §5.5). */
        public enum class FieldValueFault {
            /** A character outside `field-content`: NUL, CR, LF or another control character. */
            ForbiddenCharacter,

            /** A space or tab at the start or end of the value. */
            EdgeWhitespace,
        }

        /** The value of field [name] holds a [fault]: sent on, it could split a request or response behind an HTTP/1.1 hop (§10.3). */
        @Value
        public class InvalidFieldValue(
            public val name: String,
            public val fault: FieldValueFault,
        ) : Fields(H3Code.MessageError, "RFC 9114 section 4.1.2", "Http3/Fields/InvalidFieldValue"),
            BadMessage.Header {
            override fun describe(): String = "value of field \"$name\" has a $fault"
        }

        /** A connection-specific field [name] (§4.2: connection, keep-alive, proxy-connection, transfer-encoding, upgrade, a te other than trailers). */
        @Value
        public class ConnectionSpecificField(
            public val name: String,
        ) : Fields(H3Code.MessageError, "RFC 9114 section 4.2", "Http3/Fields/ConnectionSpecificField"),
            BadMessage.Header {
            override fun describe(): String = "connection-specific field \"$name\" in an HTTP/3 message"
        }

        /** A field section decoded to more than [limitBytes] (§4.2.2: names + values + 32 per field). */
        @Value
        public class FieldSectionTooLarge(
            public val limitBytes: ByteCount,
        ) : Fields(H3Code.MessageError, "RFC 9114 section 4.2.2", "Http3/Fields/FieldSectionTooLarge") {
            override fun describe(): String = "field section larger than $limitBytes bytes"
        }

        /** A field section held more than [limit] field lines, its pseudo-header fields not counted. */
        @Value
        public class TooManyFields(
            public val limit: Int,
        ) : Fields(H3Code.MessageError, "RFC 9114 section 4.2.2", "Http3/Fields/TooManyFields") {
            override fun describe(): String = "field section of more than $limit field lines"
        }

        /** A field section of [sizeBytes] we would send, more than the [limitBytes] the peer advertised in SETTINGS_MAX_FIELD_SECTION_SIZE (§4.2.2). Nothing was sent: the caller that tried gets this, and no code goes on the wire. */
        @Value
        public class FieldSectionExceedsPeerLimit(
            public val sizeBytes: ByteCount,
            public val limitBytes: ByteCount,
        ) : Fields(H3Code.MessageError, "RFC 9114 section 4.2.2", "Http3/Fields/FieldSectionExceedsPeerLimit") {
            /** What the caller asked to send is too large for this server. */
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun describe(): String = "field section of $sizeBytes bytes, more than the peer's limit of $limitBytes"
        }
    }

    /** The pseudo-header fields, `:method`, `:scheme`, `:authority`, `:path` and `:status`, and the host a request names (RFC 9114 section 4.3). */
    public sealed class PseudoHeaders(
        code: H3Code,
        section: String,
        path: String,
    ) : Http3Violation(code, SpecRef(section), path) {
        /** A response field section had no `:status` pseudo-header. */
        public data object StatusPseudoHeaderMissing :
            PseudoHeaders(
                H3Code.MessageError,
                "RFC 9114 section 4.3.2",
                "Http3/PseudoHeaders/StatusPseudoHeaderMissing",
            ),
            BadMessage.Status {
            override fun describe(): String = "response HEADERS missing the :status pseudo-header"
        }

        /** The `:status` pseudo-header value [raw] was not a number. */
        @Value
        public class StatusNotNumeric(
            public val raw: String,
        ) : PseudoHeaders(H3Code.MessageError, "RFC 9114 section 4.3.2", "Http3/PseudoHeaders/StatusNotNumeric"),
            BadMessage.Status {
            override fun describe(): String = "response :status was not a number: \"$raw\""
        }

        /**
         * A pseudo-header [name] a request must carry was absent (RFC 9114 §4.3.1: `:method`, `:scheme` and `:path`; §4.4: the `:authority`
         * a CONNECT names its target in). A request that names no host at all is [MissingAuthority], not this.
         */
        @Value
        public class MissingPseudoHeader(
            public val name: String,
        ) : PseudoHeaders(
                H3Code.MessageError,
                if (name == ":authority") "RFC 9114 section 4.4" else "RFC 9114 section 4.3.1",
                "Http3/PseudoHeaders/MissingPseudoHeader",
            ),
            BadMessage.Header {
            override fun describe(): String = "request HEADERS missing the $name pseudo-header"
        }

        /** An http or https request names no host: it has neither `:authority` nor a Host field (§4.3.1). The same mistake as `H1Violation.Host.MissingHost`. */
        public data object MissingAuthority :
            PseudoHeaders(
                H3Code.MessageError,
                "RFC 9114 section 4.3.1",
                "Http3/PseudoHeaders/MissingAuthority",
            ),
            BadMessage.Host {
            override fun describe(): String = "request names no host: neither :authority nor Host"
        }

        /**
         * The host a request names in [name] (`:authority` or `host`) is empty or is no `uri-host [":" port]`: it has a `user@` in front,
         * or is not a name or an address at all (§4.3.1: `:authority` carries no userinfo; RFC 9110 §7.2). The same mistake as
         * `H1Violation.Host.InvalidHost`.
         */
        @Value
        public class InvalidAuthority(
            public val name: String,
        ) : PseudoHeaders(H3Code.MessageError, "RFC 9114 section 4.3.1", "Http3/PseudoHeaders/InvalidAuthority"),
            BadMessage.Host {
            override fun describe(): String = "the host in $name is empty or is not a host"
        }

        /** The pseudo-header [name] is empty where §4.3.1 forbids it (`:path` of an http or https request). */
        @Value
        public class EmptyPseudoHeader(
            public val name: String,
        ) : PseudoHeaders(H3Code.MessageError, "RFC 9114 section 4.3.1", "Http3/PseudoHeaders/EmptyPseudoHeader"),
            BadMessage.Header {
            override fun describe(): String = "pseudo-header $name is empty"
        }

        /** The request has a second Host field (RFC 9110 §7.2): which host it is for could not be told. */
        public data object SecondHost :
            PseudoHeaders(
                H3Code.MessageError,
                "RFC 9112 section 3.2",
                "Http3/PseudoHeaders/SecondHost",
            ),
            BadMessage.Host {
            override fun describe(): String = "more than one host field"
        }

        /** The request's Host names another host or port than its `:authority` (§4.3.1). */
        public data object HostNotAuthority :
            PseudoHeaders(
                H3Code.MessageError,
                "RFC 9114 section 4.3.1",
                "Http3/PseudoHeaders/HostNotAuthority",
            ),
            BadMessage.Host {
            override fun describe(): String = "host and :authority differ"
        }

        /** The pseudo-header [name] appeared more than once (§4.3). */
        @Value
        public class DuplicatePseudoHeader(
            public val name: String,
        ) : PseudoHeaders(
                H3Code.MessageError,
                if (name == ":status") "RFC 9114 section 4.3.2" else "RFC 9114 section 4.3.1",
                "Http3/PseudoHeaders/DuplicatePseudoHeader",
            ),
            BadMessage.Header {
            override fun describe(): String = "pseudo-header $name appears more than once"
        }

        /** The pseudo-header [name] came after a regular field (§4.3: pseudo-headers precede every regular field). */
        @Value
        public class PseudoHeaderAfterRegularField(
            public val name: String,
        ) : PseudoHeaders(H3Code.MessageError, "RFC 9114 section 4.3", "Http3/PseudoHeaders/PseudoHeaderAfterRegularField"),
            BadMessage.Header {
            override fun describe(): String = "pseudo-header $name after a regular field"
        }

        /** The pseudo-header [name] is unknown, or not allowed in this kind of message (§4.3: a request's in a response, any in a trailer section, `:scheme`/`:path` of a CONNECT). */
        @Value
        public class UnexpectedPseudoHeader(
            public val name: String,
        ) : PseudoHeaders(H3Code.MessageError, "RFC 9114 section 4.3", "Http3/PseudoHeaders/UnexpectedPseudoHeader"),
            BadMessage.Header {
            override fun describe(): String = "pseudo-header $name is not allowed here"
        }
    }

    /** A message as a whole (RFC 9114 section 4.1): it ended before its head, or its content has not the length it said. */
    public sealed class Message(
        code: H3Code,
        section: String,
        path: String,
    ) : Http3Violation(code, SpecRef(section), path) {
        /** A request/response/CONNECT stream ended before its HEADERS frame ([context]). A server answers a request stream so with its [code] (H3_REQUEST_INCOMPLETE); a client reads it as the end of the exchange (truncated) and sends no code. */
        @Value
        public class StreamEndedBeforeHeaders(
            public val context: Http3FrameContext,
        ) : Message(H3Code.RequestIncomplete, "RFC 9114 section 4.1", "Http3/Message/StreamEndedBeforeHeaders") {
            /** As every message that is cut. */
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun describe(): String = "stream ended ${context.label}"
        }

        /** A `content-length` value [raw] that is not a non-negative integer, or values that differ (RFC 9110 §8.6). */
        @Value
        public class InvalidContentLength(
            public val raw: String,
        ) : Message(H3Code.MessageError, "RFC 9114 section 4.1.2", "Http3/Message/InvalidContentLength"),
            BadMessage.Length {
            override fun describe(): String = "invalid content-length: \"$raw\""
        }

        /** The content ended with [received] bytes, or went past them, where `content-length` declared [declared] (§4.1.2). */
        @Value
        public class ContentLengthMismatch(
            public val declared: Long,
            public val received: Long,
        ) : Message(H3Code.MessageError, "RFC 9114 section 4.1.2", "Http3/Message/ContentLengthMismatch"),
            BadMessage.Length {
            override fun describe(): String = "content-length declared $declared bytes, the content has $received"
        }
    }

    /** The streams a connection keeps: the control stream and the QPACK streams that must stay open, one of each, and the push stream only a server opens (RFC 9114 section 6.2). */
    public sealed class Streams(
        code: H3Code,
        section: String,
        path: String,
    ) : Http3Violation(code, SpecRef(section), path) {
        /** The peer's control stream ended before delivering SETTINGS (a critical stream closed). */
        public data object ControlStreamEndedBeforeSettings : Streams(
            H3Code.ClosedCriticalStream,
            "RFC 9114 section 6.2.1",
            "Http3/Streams/ControlStreamEndedBeforeSettings",
        ) {
            override fun describe(): String = "peer control stream ended before SETTINGS"
        }

        /** A QPACK encoder/decoder stream (a critical stream) was reset by the peer with [code] (RFC 9204 §4.2). */
        @Value
        public class QpackStreamReset(
            public val resetCode: Long,
        ) : Streams(H3Code.ClosedCriticalStream, "RFC 9204 section 4.2", "Http3/Streams/QpackStreamReset") {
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
            public val type: CriticalStreamType,
        ) : Streams(
                H3Code.ClosedCriticalStream,
                if (type == CriticalStreamType.CONTROL) "RFC 9114 section 6.2.1" else "RFC 9204 section 4.2",
                "Http3/Streams/ClosedCriticalStream",
            ) {
            override fun describe(): String = "peer closed its ${type.label} stream, which must stay open for the life of the connection"
        }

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
            public val type: CriticalStreamType,
        ) : Streams(
                H3Code.StreamCreationError,
                if (type == CriticalStreamType.CONTROL) "RFC 9114 section 6.2.1" else "RFC 9204 section 4.2",
                "Http3/Streams/DuplicateCriticalStream",
            ) {
            override fun describe(): String = "peer opened a second ${type.label} stream; only one per peer is permitted"
        }

        /** A client opened a push stream: only a server does (§6.2.2). */
        public data object PushStreamFromClient : Streams(
            H3Code.StreamCreationError,
            "RFC 9114 section 6.2.2",
            "Http3/Streams/PushStreamFromClient",
        ) {
            override fun describe(): String = "a client opened a push stream"
        }
    }

    /** A stream id or a push id used wrongly: past a limit, below one, or reused (RFC 9114 section 4.6, 5.2, 7.2), `H3_ID_ERROR`. */
    public sealed class Ids(
        code: H3Code,
        section: String,
        path: String,
    ) : Http3Violation(code, SpecRef(section), path) {
        /** A server push (a PUSH_PROMISE or a push stream) arrived though this client never sent MAX_PUSH_ID: it granted no push. */
        public data object PushDisabled : Ids(H3Code.IdError, "RFC 9114 section 4.6", "Http3/Ids/PushDisabled") {
            override fun describe(): String = "received a push but MAX_PUSH_ID was never sent (push disabled)"
        }

        /** A PRIORITY_UPDATE of [frameType] named [id], which is no request stream (not `0, 4, 8, ...`) or a push (this server makes none, RFC 9218 §7.1). */
        @Value
        public class PriorityUpdateIdInvalid(
            public val frameType: Long,
            public val id: Long,
        ) : Ids(H3Code.IdError, "RFC 9218 section 7.2", "Http3/Ids/PriorityUpdateIdInvalid") {
            override fun describe(): String =
                "PRIORITY_UPDATE (type 0x${frameType.toString(16)}) names element $id, which it cannot prioritize"
        }

        /** A GOAWAY of [id], which a server sends as the id of a client-initiated bidirectional stream (`0, 4, 8, ...`): this one names no request stream (§7.2.6). */
        @Value
        public class GoawayNotRequestStream(
            public val id: Long,
        ) : Ids(H3Code.IdError, "RFC 9114 section 7.2.6", "Http3/Ids/GoawayNotRequestStream") {
            override fun describe(): String = "GOAWAY $id names no client-initiated bidirectional stream"
        }

        /** A MAX_PUSH_ID of [requested] after one of [previous]: it cannot reduce the maximum (§7.2.7). */
        @Value
        public class MaxPushIdDecreased(
            public val previous: Long,
            public val requested: Long,
        ) : Ids(H3Code.IdError, "RFC 9114 section 7.2.7", "Http3/Ids/MaxPushIdDecreased") {
            override fun describe(): String = "MAX_PUSH_ID $requested is below the $previous received before it"
        }

        /** A GOAWAY of [requested] after one of [previous]: the identifier never goes up (§5.2). */
        @Value
        public class GoawayIncreased(
            public val previous: Long,
            public val requested: Long,
        ) : Ids(H3Code.IdError, "RFC 9114 section 5.2", "Http3/Ids/GoawayIncreased") {
            override fun describe(): String = "GOAWAY $requested is above the $previous sent before it"
        }

        /** A client's CANCEL_PUSH for [pushId]: this server promises no push, so none was mentioned (§7.2.3). */
        @Value
        public class CancelPushNotPromised(
            public val pushId: Long,
        ) : Ids(H3Code.IdError, "RFC 9114 section 7.2.3", "Http3/Ids/CancelPushNotPromised") {
            override fun describe(): String = "CANCEL_PUSH for push id $pushId, which no PUSH_PROMISE has mentioned"
        }

        /** A server's CANCEL_PUSH for [pushId], when this client sent no MAX_PUSH_ID and so granted no push (§7.2.3). */
        @Value
        public class CancelPushNotGranted(
            public val pushId: Long,
        ) : Ids(H3Code.IdError, "RFC 9114 section 7.2.3", "Http3/Ids/CancelPushNotGranted") {
            override fun describe(): String = "CANCEL_PUSH for push id $pushId, though no push was granted"
        }
    }

    /** Field compression (RFC 9204): the field section, the encoder stream and the decoder stream. */
    public sealed class Qpack(
        code: H3Code,
        section: String,
        path: String,
    ) : Http3Violation(code, SpecRef(section), path) {
        /** A QPACK encoded field section could not be decoded. */
        @Value
        public class QpackDecompressionFailed(
            public val cause: Throwable? = null,
        ) : Qpack(H3Code.QpackDecompressionFailed, "RFC 9204 section 6", "Http3/Qpack/QpackDecompressionFailed") {
            override fun describe(): String = "QPACK field-section decode failed" + (cause?.message?.let { ": $it" } ?: "")
        }

        /** A Set Dynamic Table Capacity instruction exceeded the advertised maximum. */
        @Value
        public class QpackSetCapacityExceedsMax(
            public val requested: Long,
        ) : Qpack(H3Code.QpackEncoderStreamError, "RFC 9204 section 4.3.1", "Http3/Qpack/QpackSetCapacityExceedsMax") {
            override fun describe(): String = "Set Dynamic Table Capacity $requested exceeds the advertised maximum"
        }

        /** An encoder-stream relative index referenced a missing (evicted/never-inserted) entry. */
        @Value
        public class QpackEncoderRelativeIndexMissing(
            public val relativeIndex: Long,
        ) : Qpack(H3Code.QpackEncoderStreamError, "RFC 9204 section 2.2.3", "Http3/Qpack/QpackEncoderRelativeIndexMissing") {
            override fun describe(): String = "encoder-stream relative index $relativeIndex references a missing entry"
        }

        /** An encoder-stream instruction named a static-table index out of range. */
        @Value
        public class QpackStaticNameIndexOutOfRange(
            public val index: Long,
        ) : Qpack(H3Code.QpackEncoderStreamError, "RFC 9204 section 3.1", "Http3/Qpack/QpackStaticNameIndexOutOfRange") {
            override fun describe(): String = "static name index $index out of range"
        }

        /** An inserted entry's size exceeded the dynamic table capacity. */
        @Value
        public class QpackInsertExceedsCapacity(
            public val entrySize: ByteCount,
            public val capacity: ByteCount,
        ) : Qpack(H3Code.QpackEncoderStreamError, "RFC 9204 section 3.2.2", "Http3/Qpack/QpackInsertExceedsCapacity") {
            override fun describe(): String = "inserted entry (size $entrySize) exceeds table capacity $capacity"
        }

        /** An Insert Count Increment pushed the Known Received Count past the number of inserts. */
        @Value
        public class QpackInsertCountIncrementPastInserts(
            public val increment: InsertCountDelta,
        ) : Qpack(H3Code.QpackDecoderStreamError, "RFC 9204 section 4.4.3", "Http3/Qpack/QpackInsertCountIncrementPastInserts") {
            override fun describe(): String = "Insert Count Increment ${increment.value} pushes Known Received Count past inserts"
        }

        /** A Section Acknowledgment named a stream with no outstanding section. */
        @Value
        public class QpackSectionAckWithoutOutstanding(
            public val streamId: Http3StreamId,
        ) : Qpack(H3Code.QpackDecoderStreamError, "RFC 9204 section 4.4.1", "Http3/Qpack/QpackSectionAckWithoutOutstanding") {
            override fun describe(): String = "Section Acknowledgment for stream ${streamId.id} with no outstanding section"
        }

        /** A malformed instruction body on a QPACK [stream] (RFC 9204 §4.2). */
        @Value
        public class MalformedQpackInstruction(
            public val stream: QpackStream,
            public val cause: Throwable? = null,
        ) : Qpack(
                stream.code,
                if (stream ==
                    QpackStream.ENCODER
                ) {
                    "RFC 9204 section 4.3"
                } else {
                    "RFC 9204 section 4.4"
                },
                "Http3/Qpack/MalformedQpackInstruction",
            ) {
            override fun describe(): String = "malformed QPACK ${stream.label} instruction" + (cause?.message?.let { ": $it" } ?: "")
        }

        /**
         * An instruction of [declaredBytes] on the QPACK [stream], more than the [boundBytes] one is read in. RFC 9204 §7.4: a value larger than
         * the implementation can decode is "a connection error of the appropriate type" on the encoder or decoder stream (not H3_EXCESSIVE_LOAD),
         * so the code is the [stream]'s own.
         */
        @Value
        public class QpackInstructionOverReadBound(
            public val stream: QpackStream,
            public val declaredBytes: ByteCount,
            public val boundBytes: ByteCount,
        ) : Qpack(stream.code, "RFC 9204 section 7.4", "Http3/Qpack/QpackInstructionOverReadBound") {
            override fun describe(): String =
                "QPACK ${stream.label} instruction of $declaredBytes bytes, more than the $boundBytes an instruction is read in"
        }

        /** A QPACK [stream] ended in the middle of an instruction: it is closed, which RFC 9204 §4.2 makes H3_CLOSED_CRITICAL_STREAM whatever it was saying. */
        @Value
        public class QpackInstructionTruncated(
            public val stream: QpackStream,
        ) : Qpack(H3Code.ClosedCriticalStream, "RFC 9204 section 4.2", "Http3/Qpack/QpackInstructionTruncated") {
            override fun describe(): String = "QPACK ${stream.label} stream ended mid-instruction"
        }

        /** More than the [limit] streams we advertised in SETTINGS_QPACK_BLOCKED_STREAMS waited on the encoder stream at once (RFC 9204 §2.1.2). */
        @Value
        public class QpackBlockedStreamsExceeded(
            public val limit: Long,
        ) : Qpack(H3Code.QpackDecompressionFailed, "RFC 9204 section 2.1.2", "Http3/Qpack/QpackBlockedStreamsExceeded") {
            override fun describe(): String = "more than $limit streams blocked on the QPACK encoder stream"
        }
    }

    /** A peer used up a bound this side keeps against load that costs it more than the peer (RFC 9114 section 10.5), `H3_EXCESSIVE_LOAD`. */
    public sealed class Abuse(
        code: H3Code,
        section: String,
        path: String,
    ) : Http3Violation(code, SpecRef(section), path) {
        /** A frame of [declaredBytes], more than the [boundBytes] a frame is received in (RFC 9114 §10.5). */
        @Value
        public class FrameOverReadBound(
            public val declaredBytes: ByteCount,
            public val boundBytes: ByteCount,
        ) : Abuse(H3Code.ExcessiveLoad, "RFC 9114 section 10.5", "Http3/Abuse/FrameOverReadBound") {
            override fun describe(): String = "HTTP/3 frame of $declaredBytes bytes, more than the $boundBytes a frame is received in"
        }

        /** The peer sent [atLeast] bytes of what a reader must ignore (§9), one after the other and with nothing else between: more than is sent between two pieces of content (§10.5). */
        @Value
        public class NothingButIgnored(
            public val atLeast: ByteCount,
        ) : Abuse(H3Code.ExcessiveLoad, "RFC 9114 section 10.5", "Http3/Abuse/NothingButIgnored") {
            override fun describe(): String = "$atLeast of frames or capsules to ignore, and nothing else between them"
        }

        /** More than [atOnce] streams of the connection were given up at once, or in a quick row, for [NothingButIgnored] or as unknown streams without an end (§10.5). */
        @Value
        public class TooManyStreamsGivenUp(
            public val atOnce: Int,
        ) : Abuse(H3Code.ExcessiveLoad, "RFC 9114 section 10.5", "Http3/Abuse/TooManyStreamsGivenUp") {
            override fun describe(): String = "more than $atOnce streams that went on with nothing but input to ignore"
        }

        /**
         * The peer let go of request after request and gave our QPACK decoder stream no credit for the Stream Cancellations it is owed for them
         * (RFC 9204 §4.4.2): more than [atMost] waited (§10.5).
         */
        @Value
        public class TooManyCancellationsOwed(
            public val atMost: Int,
        ) : Abuse(H3Code.ExcessiveLoad, "RFC 9114 section 10.5", "Http3/Abuse/TooManyCancellationsOwed") {
            override fun describe(): String = "more than $atMost QPACK stream cancellations that the peer gave no credit for"
        }
    }

    /** WebTransport over HTTP/3 (draft-ietf-webtrans-http3-17): its setting, its streams, its session ids and its close capsule. A draft, not an RFC: the sections are the revision this library implements. */
    public sealed class WebTransportH3(
        code: H3Code,
        section: String,
        path: String,
    ) : Http3Violation(code, SpecRef(section), path) {
        /** A server's `SETTINGS_WT_ENABLED` was [value], above the 1 that draft-ietf-webtrans-http3-17 §3.1 allows. */
        @Value
        public class WebTransportEnabledOutOfRange(
            public val value: Long,
        ) : WebTransportH3(
                H3Code.SettingsError,
                "draft-ietf-webtrans-http3-17 section 3.1",
                "Http3/WebTransportH3/WebTransportEnabledOutOfRange",
            ) {
            override fun describe(): String = "SETTINGS_WT_ENABLED was $value; only 0 and 1 are defined"
        }

        /** A WebTransport CLOSE_SESSION capsule was shorter than its 4-byte error code (draft §5). */
        public data object WebTransportCloseCapsuleTooShort : WebTransportH3(
            H3Code.MessageError,
            "draft-ietf-webtrans-http3-17 section 6",
            "Http3/WebTransportH3/WebTransportCloseCapsuleTooShort",
        ) {
            override fun describe(): String = "WT_CLOSE_SESSION capsule shorter than its 4-byte error code"
        }

        /**
         * A WebTransport CLOSE_SESSION capsule's Application Error Message was not valid UTF-8
         * (draft §6 requires the reason be UTF-8). Without this typed rejection the strict decoder
         * throws a raw `MalformedInputException` — an untyped parser crash.
         */
        @Value
        public class WebTransportCloseReasonNotUtf8(
            public val cause: Throwable? = null,
        ) : WebTransportH3(
                H3Code.MessageError,
                "draft-ietf-webtrans-http3-17 section 6",
                "Http3/WebTransportH3/WebTransportCloseReasonNotUtf8",
            ) {
            override fun describe(): String = "WT_CLOSE_SESSION reason was not valid UTF-8"
        }

        /** A WT_CLOSE_SESSION reason of [bytes], over the 1024 the draft allows (§6). */
        @Value
        public class WebTransportCloseReasonTooLong(
            public val bytes: ByteCount,
        ) : WebTransportH3(
                H3Code.MessageError,
                "draft-ietf-webtrans-http3-17 section 6",
                "Http3/WebTransportH3/WebTransportCloseReasonTooLong",
            ) {
            override fun describe(): String = "WT_CLOSE_SESSION reason of $bytes, over 1024 bytes"
        }

        /** A WT_DRAIN_SESSION capsule whose value was [bytes] long: it has none (RFC 9297 §3.3 asks a capsule for exactly its fields). */
        @Value
        public class WebTransportDrainNotEmpty(
            public val bytes: ByteCount,
        ) : WebTransportH3(H3Code.MessageError, "RFC 9297 section 3.3", "Http3/WebTransportH3/WebTransportDrainNotEmpty") {
            override fun describe(): String = "WT_DRAIN_SESSION carried $bytes; it carries nothing"
        }

        /** A capsule of [type] that WebTransport over HTTP/3 prohibits (WT_MAX_STREAM_DATA and WT_STREAM_DATA_BLOCKED, §5.4). */
        @Value
        public class WebTransportCapsuleProhibited(
            public val type: Long,
        ) : WebTransportH3(
                H3Code.MessageError,
                "draft-ietf-webtrans-http3-17 section 5.4",
                "Http3/WebTransportH3/WebTransportCapsuleProhibited",
            ) {
            override fun describe(): String = "capsule type 0x${type.toString(16)} is prohibited over HTTP/3"
        }

        /** Data on a session's CONNECT stream after WT_CLOSE_SESSION (§6). */
        public data object WebTransportBytesAfterClose : WebTransportH3(
            H3Code.MessageError,
            "draft-ietf-webtrans-http3-17 section 6",
            "Http3/WebTransportH3/WebTransportBytesAfterClose",
        ) {
            override fun describe(): String = "stream data after WT_CLOSE_SESSION"
        }

        /** A session's CONNECT stream ended inside a capsule, [bytes] of it read (RFC 9297 §3.3). */
        @Value
        public class WebTransportCapsuleTruncated(
            public val bytes: ByteCount,
        ) : WebTransportH3(H3Code.MessageError, "RFC 9297 section 3.3", "Http3/WebTransportH3/WebTransportCapsuleTruncated") {
            override fun describe(): String = "the CONNECT stream ended inside a capsule, $bytes of it read"
        }

        /**
         * `WT_STREAM` (0x41) read as a frame type: draft-ietf-webtrans-http3-17 §4.3 allows it only as the first bytes of a
         * bidirectional stream, and anywhere else it is a connection error.
         */
        public data object WebTransportStreamSignalOutOfPlace : WebTransportH3(
            H3Code.FrameUnexpected,
            "draft-ietf-webtrans-http3-17 section 4.3",
            "Http3/WebTransportH3/WebTransportStreamSignalOutOfPlace",
        ) {
            override fun describe(): String = "WT_STREAM (0x41) as a frame type, not as the first bytes of a bidirectional stream"
        }

        /** A WebTransport stream named session [sessionId], which is not a client-initiated bidirectional stream id (§4). */
        @Value
        public class WebTransportSessionIdInvalid(
            public val sessionId: Long,
        ) : WebTransportH3(H3Code.IdError, "draft-ietf-webtrans-http3-17 section 4", "Http3/WebTransportH3/WebTransportSessionIdInvalid") {
            override fun describe(): String = "WebTransport session id $sessionId is not a client-initiated bidirectional stream id"
        }

        /**
         * A server-initiated bidirectional stream whose first varint was [firstVarInt], not WebTransport's 0x41 signal: with
         * WebTransport on that is the only use of one (RFC 9114 §6.1).
         */
        @Value
        public class ServerBidiStreamNotWebTransport(
            public val firstVarInt: Long,
        ) : WebTransportH3(H3Code.StreamCreationError, "RFC 9114 section 6.1", "Http3/WebTransportH3/ServerBidiStreamNotWebTransport") {
            override fun describe(): String = "a server-initiated bidirectional stream began 0x${firstVarInt.toString(16)}, not WT_STREAM"
        }
    }

    /** UDP tunnels (RFC 9298): the payload of their HTTP datagrams and the capsules on their request stream. */
    public sealed class UdpTunnelH3(
        code: H3Code,
        section: String,
        path: String,
    ) : Http3Violation(code, SpecRef(section), path) {
        /** An HTTP Datagram of a tunnel ended inside, or before, its Context ID (RFC 9298 §5). */
        public data object UdpTunnelContextIdCut :
            UdpTunnelH3(H3Code.DatagramError, "RFC 9298 section 5", "Http3/UdpTunnelH3/UdpTunnelContextIdCut") {
            override fun describe(): String = "an HTTP Datagram of a UDP tunnel ended inside its Context ID"
        }

        /** A UDP payload of [bytes], where UDP carries at most 65,527 (RFC 9298 §5). */
        @Value
        public class UdpTunnelPayloadTooLong(
            public val bytes: ByteCount,
        ) : UdpTunnelH3(H3Code.DatagramError, "RFC 9298 section 5", "Http3/UdpTunnelH3/UdpTunnelPayloadTooLong") {
            override fun describe(): String = "a UDP payload of $bytes, over the 65,527 bytes UDP carries"
        }

        /** The request stream was finished [bytes] into a capsule (RFC 9297 §3.3). */
        @Value
        public class UdpTunnelCapsuleTruncated(
            public val bytes: ByteCount,
        ) : UdpTunnelH3(H3Code.MessageError, "RFC 9297 section 3.3", "Http3/UdpTunnelH3/UdpTunnelCapsuleTruncated") {
            override fun describe(): String = "the stream of a UDP tunnel was finished $bytes into a capsule"
        }

        /** A datagram of a relay had Context ID 0, which there stands for nobody (draft-ietf-masque-connect-udp-listen-16 §3). */
        public data object UdpRelayContextZero :
            UdpTunnelH3(
                H3Code.DatagramError,
                "draft-ietf-masque-connect-udp-listen-16 section 3",
                "Http3/UdpTunnelH3/UdpRelayContextZero",
            ) {
            override fun describe(): String = "an HTTP Datagram of a relay had Context ID 0"
        }

        /** A datagram that names its peer began with no address of IP version 4 or 6 (draft-ietf-masque-connect-udp-listen-16 §4). */
        public data object UdpRelayNoAddress :
            UdpTunnelH3(H3Code.DatagramError, "draft-ietf-masque-connect-udp-listen-16 section 4", "Http3/UdpTunnelH3/UdpRelayNoAddress") {
            override fun describe(): String = "an HTTP Datagram of a relay that has to name its peer had no address"
        }

        /** A capsule about a relay's Context IDs broke the rule [fault] names (draft-ietf-masque-connect-udp-listen-16 §3). */
        @Value
        public class UdpRelayCapsuleMalformed(
            public val fault: UdpRelayCapsuleFault,
        ) : UdpTunnelH3(
                H3Code.MessageError,
                "draft-ietf-masque-connect-udp-listen-16 section 3",
                "Http3/UdpTunnelH3/UdpRelayCapsuleMalformed",
            ) {
            override fun describe(): String = "a malformed capsule of a relay: $fault"
        }

        /** The peer asked for more than [limit] answers about Context IDs without reading them (draft-ietf-masque-connect-udp-listen-16 §9). */
        @Value
        public class UdpRelayAnswersUnread(
            public val limit: Int,
        ) : UdpTunnelH3(
                H3Code.ExcessiveLoad,
                "draft-ietf-masque-connect-udp-listen-16 section 9",
                "Http3/UdpTunnelH3/UdpRelayAnswersUnread",
            ) {
            override fun describe(): String = "more than $limit capsules of a relay waited for the peer to read"
        }
    }

    /** HTTP Datagrams (RFC 9297 section 2.1), `H3_DATAGRAM_ERROR` and the setting that turns them on. */
    public sealed class Datagram(
        code: H3Code,
        section: String,
        path: String,
    ) : Http3Violation(code, SpecRef(section), path) {
        /** SETTINGS_H3_DATAGRAM (RFC 9297 §2.1.1) carried [value]; it is 0 or 1. */
        @Value
        public class DatagramSettingOutOfRange(
            public val value: Long,
        ) : Datagram(H3Code.SettingsError, "RFC 9297 section 2.1.1", "Http3/Datagram/DatagramSettingOutOfRange") {
            override fun describe(): String = "SETTINGS_H3_DATAGRAM was $value; only 0 and 1 are defined"
        }

        /** An HTTP Datagram ended inside, or before, its Quarter Stream ID (RFC 9297 §2.1). */
        public data object DatagramTooShort : Datagram(H3Code.DatagramError, "RFC 9297 section 2.1", "Http3/Datagram/DatagramTooShort") {
            override fun describe(): String = "an HTTP Datagram ended inside its Quarter Stream ID"
        }

        /** An HTTP Datagram named Quarter Stream ID [quarter], over 2^60-1 (RFC 9297 §2.1). */
        @Value
        public class DatagramQuarterIdTooLarge(
            public val quarter: Long,
        ) : Datagram(H3Code.DatagramError, "RFC 9297 section 2.1", "Http3/Datagram/DatagramQuarterIdTooLarge") {
            override fun describe(): String = "an HTTP Datagram named Quarter Stream ID $quarter, over 2^60-1"
        }
    }

    // --- Not broken rules: how a stream or the connection ended -----------------------------------

    /** The peer reset the stream with [code] while it was being read. */
    @Value
    public class StreamResetByPeer(
        public val resetCode: Long,
    ) : Http3Violation(H3Code.GeneralProtocolError, SpecRef("RFC 9114 section 4.1.1"), "Http3/StreamResetByPeer") {
        /** It broke no rule: it ended the stream. */
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun describe(): String = "stream was reset by the peer"
    }

    /**
     * A peer-initiated [streamId] said nothing for [deadline] before the router could tell what it was:
     * a bidirectional stream's WebTransport signal, or a unidirectional stream's type, never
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
     * needed", sent as RESET_STREAM + STOP_SENDING; The connection survives.
     *
     * The server has the same two shapes — the WebTransport peek on a client bidirectional stream,
     * and a request stream whose HEADERS never arrive — and abandons them the same way. §4.1.1 gives a
     * server `H3_REQUEST_CANCELLED` for a request it abandons after partial processing; for one it never
     * processed at all it prefers `H3_REQUEST_REJECTED`, a refinement this violation does not make: it
     * names a stall identically on both roles.
     */
    @Value
    public class PeerStreamDeadlineExpired(
        public val streamId: Http3StreamId,
        public val deadline: Duration,
        public val cause: Throwable? = null,
    ) : Http3Violation(H3Code.RequestCancelled, SpecRef("RFC 9114 section 4.1.1"), "Http3/PeerStreamDeadlineExpired") {
        /** It broke no rule: it was silent. */
        override val kind: FailureKind get() = FailureKind.tooSlow

        override fun describe(): String =
            "peer ${if (streamId.isUnidirectional) "unidirectional" else "bidirectional"} stream ${streamId.id} " +
                "sent nothing for $deadline while this endpoint waited on it; abandoned with H3_REQUEST_CANCELLED"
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
        public val stream: QpackStream,
        public val cause: Throwable? = null,
    ) : Http3Violation(stream.code, SpecRef("RFC 9204 section 4.2"), "Http3/QpackPumpDeadlineExpired") {
        /** It broke no rule: this side read with a deadline where none belongs. */
        override val kind: FailureKind get() = FailureKind.unexpected

        override fun describe(): String = "QPACK ${stream.label} stream read hit its deadline while the pump was waiting for the peer"
    }

    /** The connection closed before the peer's SETTINGS were received. */
    public data object ConnectionClosedBeforeSettings : Http3Violation(
        H3Code.GeneralProtocolError,
        SpecRef("RFC 9114 section 6.2.1"),
        "Http3/ConnectionClosedBeforeSettings",
    ) {
        /** It broke no rule: the connection went. */
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun describe(): String = "connection closed before the peer's SETTINGS were received"
    }

    /** A non-typed error surfaced while reading the control stream. */
    @Value
    public class ControlStreamError(
        public val cause: Throwable? = null,
    ) : Http3Violation(H3Code.GeneralProtocolError, SpecRef("RFC 9114 section 6.2.1"), "Http3/ControlStreamError") {
        /** It broke no rule that anybody named. */
        override val kind: FailureKind get() = FailureKind.unexpected

        override fun describe(): String = "control stream error" + (cause?.message?.let { ": $it" } ?: "")
    }
}

/** What a capsule about a relay's Context IDs did wrong (draft-ietf-masque-connect-udp-listen-16 section 3). */
@ExperimentalHttpApi
public enum class UdpRelayCapsuleFault {
    /** Its octets are not those of its type. */
    Layout,

    /** It is about Context ID 0. */
    ContextZero,

    /** It assigns an id only the other end allocates: a client's are even, a proxy's odd. */
    WrongEnd,

    /** It assigns an id a second time. */
    Repeated,

    /** The client opened a second context for datagrams that name their peer. */
    SecondUncompressed,

    /** The proxy opened such a context, which only the client may. */
    UncompressedByProxy,

    /** It assigns a second id to one address. */
    AddressTaken,

    /** It agrees to an id nobody offered. */
    AckNeverAsked,
}

/**
 * Where a frame appeared — the context for [Http3Violation.Placement.UnexpectedFrame] and
 * [Http3Violation.Message.StreamEndedBeforeHeaders]. The [label] is a trailing clause that reads naturally after
 * both "unexpected frame type 0xNN …" and "stream ended …".
 */
@ExperimentalHttpApi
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
@ExperimentalHttpApi
public enum class QpackStream(
    public val label: String,
    public val streamErrorCode: Long,
) {
    ENCODER("encoder", Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR),
    DECODER("decoder", Http3ErrorCode.QPACK_DECODER_STREAM_ERROR),
    ;

    /** [streamErrorCode] as the named code (`QPACK_ENCODER_STREAM_ERROR`, `QPACK_DECODER_STREAM_ERROR`). */
    public val code: H3Code get() = H3Code.decode(streamErrorCode)
}

/** The wire frame-type code of any [Http3Frame] (the modeled variant's type, or [Http3Frame.Unknown.type]). */
@ExperimentalHttpApi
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
@ExperimentalHttpApi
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
@ExperimentalHttpApi
@InternalHttpApi
public fun isMalformedInput(e: Throwable): Boolean =
    e is DecodeException || e is MalformedTextException || e is BufferUnderflowException || e is Http3StreamException

/** The underlying buffer/codec failure a cause-bearing violation wrapped, chained into the exception. */
private fun Http3Violation.causeOrNull(): Throwable? =
    when (this) {
        is Http3Violation.Frame.MalformedFrame -> cause
        is Http3Violation.Qpack.QpackDecompressionFailed -> cause
        is Http3Violation.Qpack.MalformedQpackInstruction -> cause
        is Http3Violation.QpackPumpDeadlineExpired -> cause
        is Http3Violation.PeerStreamDeadlineExpired -> cause
        is Http3Violation.WebTransportH3.WebTransportCloseReasonNotUtf8 -> cause
        is Http3Violation.ControlStreamError -> cause
        else -> null
    }

/** The identifier a peer's GOAWAY carries, which never rises above [previous] (RFC 9114 §5.2): else H3_ID_ERROR. */
@InternalHttpApi
internal fun Http3Frame.GoAway.loweringFrom(previous: Long): Long {
    if (id > previous) throw Http3StreamException(Http3Violation.Ids.GoawayIncreased(previous, id))
    return id
}
