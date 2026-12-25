package com.ditchoom.http.h3

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.outcome.Value

/** The [Http3Violation]s no caller needs to name: each reaches one as its error code and description. */
@InternalHttpApi
public object Http3Fault {
    /** A field name [name] with an upper-case letter: HTTP/3 field names are lower case on the wire (§4.2). */
    @Value
    public class FieldNameNotLowercase(
        val name: String,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "field name \"$name\" is not lower case"
    }

    /** A field name [name] that is not an HTTP token (empty, or with a character outside RFC 9110 §5.6.2's `tchar`): an intermediary cannot translate it to HTTP/1.1 (§10.3). */
    @Value
    public class InvalidFieldName(
        val name: String,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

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
        val name: String,
        val fault: FieldValueFault,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "value of field \"$name\" has a $fault"
    }

    /** The pseudo-header [name] is empty where §4.3.1 forbids it (`:path` of an http or https request). */
    @Value
    public class EmptyPseudoHeader(
        val name: String,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "pseudo-header $name is empty"
    }

    /** A connection-specific field [name] (§4.2: connection, keep-alive, proxy-connection, transfer-encoding, upgrade, a te other than trailers). */
    @Value
    public class ConnectionSpecificField(
        val name: String,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "connection-specific field \"$name\" in an HTTP/3 message"
    }

    /** The request lacks the pseudo-header [name] that §4.3.1 makes mandatory (`:method`, `:scheme` and `:path`; a CONNECT's `:method` and `:authority`), or names no host at all (`:authority`, else Host). */
    @Value
    public class MissingPseudoHeader(
        val name: String,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "mandatory pseudo-header $name is absent"
    }

    /** The request has a second Host field (RFC 9110 §7.2): which host it is for could not be told. */
    public data object SecondHost : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "more than one host field"
    }

    /** The request's Host names another host or port than its `:authority` (§4.3.1). */
    public data object HostNotAuthority : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "host and :authority differ"
    }

    /** The pseudo-header [name] appeared more than once (§4.3). */
    @Value
    public class DuplicatePseudoHeader(
        val name: String,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "pseudo-header $name appears more than once"
    }

    /** The pseudo-header [name] came after a regular field (§4.3: pseudo-headers precede every regular field). */
    @Value
    public class PseudoHeaderAfterRegularField(
        val name: String,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "pseudo-header $name after a regular field"
    }

    /** The pseudo-header [name] is unknown, or not allowed in this kind of message (§4.3: a request's in a response, any in a trailer section, `:scheme`/`:path` of a CONNECT). */
    @Value
    public class UnexpectedPseudoHeader(
        val name: String,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "pseudo-header $name is not allowed here"
    }

    /** A `content-length` value [raw] that is not a non-negative integer, or values that differ (RFC 9110 §8.6). */
    @Value
    public class InvalidContentLength(
        val raw: String,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "invalid content-length: \"$raw\""
    }

    /** The content ended with [received] bytes, or went past them, where `content-length` declared [declared] (§4.1.2). */
    @Value
    public class ContentLengthMismatch(
        val declared: Long,
        val received: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "content-length declared $declared bytes, the content has $received"
    }

    /** A field section decoded to more than [limitBytes] (§4.2.2: names + values + 32 per field). */
    @Value
    public class FieldSectionTooLarge(
        val limitBytes: ByteCount,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "field section larger than $limitBytes bytes"
    }

    /** A field section of [sizeBytes] we would send, more than the [limitBytes] the peer advertised in SETTINGS_MAX_FIELD_SECTION_SIZE. Nothing was sent. */
    @Value
    public class FieldSectionExceedsPeerLimit(
        val sizeBytes: ByteCount,
        val limitBytes: ByteCount,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.MESSAGE_ERROR

        override fun describe(): String = "field section of $sizeBytes bytes, more than the peer's limit of $limitBytes"
    }

    /** More than the [limit] streams we advertised in SETTINGS_QPACK_BLOCKED_STREAMS waited on the encoder stream at once (RFC 9204 §2.1.2). */
    @Value
    public class QpackBlockedStreamsExceeded(
        val limit: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.QPACK_DECOMPRESSION_FAILED

        override fun describe(): String = "more than $limit streams blocked on the QPACK encoder stream"
    }

    /** A PRIORITY_UPDATE of [frameType] named [id], which is no request stream (not `0, 4, 8, ...`) or a push (this server makes none, RFC 9218 §7.1). */
    @Value
    public class PriorityUpdateIdInvalid(
        val frameType: Long,
        val id: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.ID_ERROR

        override fun describe(): String = "PRIORITY_UPDATE (type 0x${frameType.toString(16)}) names element $id, which it cannot prioritize"
    }

    /** A MAX_PUSH_ID of [requested] after one of [previous]: it cannot reduce the maximum (§7.2.7). */
    @Value
    public class MaxPushIdDecreased(
        val previous: Long,
        val requested: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.ID_ERROR

        override fun describe(): String = "MAX_PUSH_ID $requested is below the $previous received before it"
    }

    /** A GOAWAY of [requested] after one of [previous]: the identifier never goes up (§5.2). */
    @Value
    public class GoawayIncreased(
        val previous: Long,
        val requested: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.ID_ERROR

        override fun describe(): String = "GOAWAY $requested is above the $previous sent before it"
    }

    /** A client's CANCEL_PUSH for [pushId]: this server promises no push, so none was mentioned (§7.2.3). */
    @Value
    public class CancelPushNotPromised(
        val pushId: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.ID_ERROR

        override fun describe(): String = "CANCEL_PUSH for push id $pushId, which no PUSH_PROMISE has mentioned"
    }

    /** A server's CANCEL_PUSH for [pushId], when this client sent no MAX_PUSH_ID and so granted no push (§7.2.3). */
    @Value
    public class CancelPushNotGranted(
        val pushId: Long,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.ID_ERROR

        override fun describe(): String = "CANCEL_PUSH for push id $pushId, though no push was granted"
    }

    /** The peer sent [atLeast] bytes of what a reader must ignore (§9), one after the other and with nothing else between: more than is sent between two pieces of content (§10.5). */
    @Value
    public class NothingButIgnored(
        val atLeast: ByteCount,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.EXCESSIVE_LOAD

        override fun describe(): String = "$atLeast of frames or capsules to ignore, and nothing else between them"
    }

    /** More than [atOnce] streams of the connection were given up at once, or in a quick row, for [NothingButIgnored] or as unknown streams without an end (§10.5). */
    @Value
    public class TooManyStreamsGivenUp(
        val atOnce: Int,
    ) : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.EXCESSIVE_LOAD

        override fun describe(): String = "more than $atOnce streams that went on with nothing but input to ignore"
    }

    /** A client opened a push stream: only a server does (§6.2.2). */
    public data object PushStreamFromClient : Http3Violation {
        override val errorCode: Long get() = Http3ErrorCode.STREAM_CREATION_ERROR

        override fun describe(): String = "a client opened a push stream"
    }
}

/** The identifier a peer's GOAWAY carries, which never rises above [previous] (RFC 9114 §5.2): else H3_ID_ERROR. */
@InternalHttpApi
internal fun Http3Frame.GoAway.loweringFrom(previous: Long): Long {
    if (id > previous) throw Http3StreamException(Http3Fault.GoawayIncreased(previous, id))
    return id
}
