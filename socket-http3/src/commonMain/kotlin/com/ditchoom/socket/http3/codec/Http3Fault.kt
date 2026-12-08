package com.ditchoom.socket.http3.codec

/** The [Http3Violation]s no caller needs to name: each reaches one as its error code and description. */
internal object Http3Fault {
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
}
