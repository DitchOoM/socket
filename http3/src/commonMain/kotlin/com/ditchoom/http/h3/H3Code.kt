package com.ditchoom.http.h3

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.outcome.CodeDecoder
import com.ditchoom.outcome.End
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.Value
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.describe
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.asEnd

/**
 * An HTTP/3 error code: RFC 9114 section 8.1, the three of RFC 9204 section 6 and `H3_DATAGRAM_ERROR` of RFC 9297 section 2.1.
 * The code of every HTTP/3 [Http3Violation], so a log line and an observer name it (`H3_FRAME_ERROR(0x106)`), not just
 * number it. Exhaustive: the codes the RFCs define, and [Unknown] for any other value a peer sends, so a `when` needs no `else`.
 * The numbers are also constants in [Http3ErrorCode].
 */
@ExperimentalHttpApi
public sealed interface H3Code : WireCode {
    /** 0x100: not an error: a graceful close, or a stream the peer need not go on with. */
    public data object NoError : H3Code {
        override val wire: Long get() = 0x100

        override val name: String get() = "H3_NO_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x101: a rule was broken that no more specific code names. */
    public data object GeneralProtocolError : H3Code {
        override val wire: Long get() = 0x101

        override val name: String get() = "H3_GENERAL_PROTOCOL_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x102: the peer failed on its own. */
    public data object InternalError : H3Code {
        override val wire: Long get() = 0x102

        override val name: String get() = "H3_INTERNAL_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x103: the peer created a stream this side does not accept. */
    public data object StreamCreationError : H3Code {
        override val wire: Long get() = 0x103

        override val name: String get() = "H3_STREAM_CREATION_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x104: a stream the connection needs was closed or reset. */
    public data object ClosedCriticalStream : H3Code {
        override val wire: Long get() = 0x104

        override val name: String get() = "H3_CLOSED_CRITICAL_STREAM"

        override fun toString(): String = describe()
    }

    /** 0x105: a frame came where it is not permitted. */
    public data object FrameUnexpected : H3Code {
        override val wire: Long get() = 0x105

        override val name: String get() = "H3_FRAME_UNEXPECTED"

        override fun toString(): String = describe()
    }

    /** 0x106: a frame does not fit its layout, or has an invalid size. */
    public data object FrameError : H3Code {
        override val wire: Long get() = 0x106

        override val name: String get() = "H3_FRAME_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x107: the peer behaves in a way that may generate excessive load. */
    public data object ExcessiveLoad : H3Code {
        override val wire: Long get() = 0x107

        override val name: String get() = "H3_EXCESSIVE_LOAD"

        override val kind: FailureKind get() = FailureKind.busy

        override fun toString(): String = describe()
    }

    /** 0x108: a stream id or push id was used wrongly: past a limit, below one, reused. */
    public data object IdError : H3Code {
        override val wire: Long get() = 0x108

        override val name: String get() = "H3_ID_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x109: the payload of a SETTINGS frame is wrong. */
    public data object SettingsError : H3Code {
        override val wire: Long get() = 0x109

        override val name: String get() = "H3_SETTINGS_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x10a: no SETTINGS frame came first on the control stream. */
    public data object MissingSettings : H3Code {
        override val wire: Long get() = 0x10a

        override val name: String get() = "H3_MISSING_SETTINGS"

        override fun toString(): String = describe()
    }

    /** 0x10b: a request was refused before any processing: safe to send again. */
    public data object RequestRejected : H3Code {
        override val wire: Long get() = 0x10b

        override val name: String get() = "H3_REQUEST_REJECTED"

        override val kind: FailureKind get() = FailureKind.busy

        override fun toString(): String = describe()
    }

    /** 0x10c: the request or its response is cancelled. */
    public data object RequestCancelled : H3Code {
        override val wire: Long get() = 0x10c

        override val name: String get() = "H3_REQUEST_CANCELLED"

        override fun toString(): String = describe()
    }

    /** 0x10d: the stream ended without a whole request. */
    public data object RequestIncomplete : H3Code {
        override val wire: Long get() = 0x10d

        override val name: String get() = "H3_REQUEST_INCOMPLETE"

        override fun toString(): String = describe()
    }

    /** 0x10e: an HTTP message is malformed. */
    public data object MessageError : H3Code {
        override val wire: Long get() = 0x10e

        override val name: String get() = "H3_MESSAGE_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x10f: the connection a CONNECT opened was reset or closed. */
    public data object ConnectError : H3Code {
        override val wire: Long get() = 0x10f

        override val name: String get() = "H3_CONNECT_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x110: the operation cannot be served over HTTP/3: retry over HTTP/1.1. */
    public data object VersionFallback : H3Code {
        override val wire: Long get() = 0x110

        override val name: String get() = "H3_VERSION_FALLBACK"

        override val kind: FailureKind get() = FailureKind.declined

        override fun toString(): String = describe()
    }

    /** 0x33: an HTTP Datagram is malformed (RFC 9297 section 2.1). */
    public data object DatagramError : H3Code {
        override val wire: Long get() = 0x33

        override val name: String get() = "H3_DATAGRAM_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x200: a field section could not be decoded (RFC 9204 section 6). */
    public data object QpackDecompressionFailed : H3Code {
        override val wire: Long get() = 0x200

        override val name: String get() = "QPACK_DECOMPRESSION_FAILED"

        override fun toString(): String = describe()
    }

    /** 0x201: the encoder stream could not be read (RFC 9204 section 6). */
    public data object QpackEncoderStreamError : H3Code {
        override val wire: Long get() = 0x201

        override val name: String get() = "QPACK_ENCODER_STREAM_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x202: the decoder stream could not be read (RFC 9204 section 6). */
    public data object QpackDecoderStreamError : H3Code {
        override val wire: Long get() = 0x202

        override val name: String get() = "QPACK_DECODER_STREAM_ERROR"

        override fun toString(): String = describe()
    }

    /** A code the RFCs do not define; RFC 9114 section 9 says to treat an unknown one as [NoError]. */
    @Value
    public class Unknown(
        override val wire: Long,
    ) : H3Code {
        override val name: String get() = "UNKNOWN"

        override fun toString(): String = describe()
    }

    public companion object : CodeDecoder {
        /** The code for [wire]: a known one allocates nothing. */
        override fun decode(wire: Long): H3Code =
            when (wire) {
                0x100L -> NoError
                0x101L -> GeneralProtocolError
                0x102L -> InternalError
                0x103L -> StreamCreationError
                0x104L -> ClosedCriticalStream
                0x105L -> FrameUnexpected
                0x106L -> FrameError
                0x107L -> ExcessiveLoad
                0x108L -> IdError
                0x109L -> SettingsError
                0x10aL -> MissingSettings
                0x10bL -> RequestRejected
                0x10cL -> RequestCancelled
                0x10dL -> RequestIncomplete
                0x10eL -> MessageError
                0x10fL -> ConnectError
                0x110L -> VersionFallback
                0x33L -> DatagramError
                0x200L -> QpackDecompressionFailed
                0x201L -> QpackEncoderStreamError
                0x202L -> QpackDecoderStreamError
                else -> Unknown(wire)
            }
    }
}

/** This end, with the code of a close by the peer's HTTP/3 named: it says whether the server is full. */
internal fun QuicConnectionEnd.asHttp3End(): End =
    when (this) {
        is QuicConnectionEnd.ByASide.ByPeerApplication -> End.PeerClosed(H3Code.decode(code.value), PeerReason.of(reason))
        else -> asEnd()
    }
