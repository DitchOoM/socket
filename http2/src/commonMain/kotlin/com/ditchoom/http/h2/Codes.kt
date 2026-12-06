package com.ditchoom.http.h2

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.sansio.EndDetail
import com.ditchoom.sansio.FrameKind

/**
 * An HTTP/2 error code (RFC 9113 §7): the code of every HTTP/2 `End` (RST_STREAM, GOAWAY, a violation). Exhaustive:
 * the fourteen codes the RFC defines, and [Unrecognized] for any other value a peer sends, so a `when` needs no `else`.
 */
@ExperimentalHttpApi
public sealed interface H2Code {
    /** The 32-bit value on the wire. */
    public val raw: Long

    /** 0x0: not an error (a graceful GOAWAY, or a stream the server no longer needs the rest of). */
    public object NoError : H2Code {
        override val raw: Long get() = 0x0

        override fun toString(): String = "NO_ERROR"
    }

    /** 0x1: an unspecific protocol error. */
    public object ProtocolError : H2Code {
        override val raw: Long get() = 0x1

        override fun toString(): String = "PROTOCOL_ERROR"
    }

    /** 0x2: the peer failed on its own. */
    public object InternalError : H2Code {
        override val raw: Long get() = 0x2

        override fun toString(): String = "INTERNAL_ERROR"
    }

    /** 0x3: flow control was broken. */
    public object FlowControlError : H2Code {
        override val raw: Long get() = 0x3

        override fun toString(): String = "FLOW_CONTROL_ERROR"
    }

    /** 0x4: SETTINGS were not acknowledged in time. */
    public object SettingsTimeout : H2Code {
        override val raw: Long get() = 0x4

        override fun toString(): String = "SETTINGS_TIMEOUT"
    }

    /** 0x5: a frame arrived for a stream that was already half-closed. */
    public object StreamClosed : H2Code {
        override val raw: Long get() = 0x5

        override fun toString(): String = "STREAM_CLOSED"
    }

    /** 0x6: a frame had the wrong size. */
    public object FrameSizeError : H2Code {
        override val raw: Long get() = 0x6

        override fun toString(): String = "FRAME_SIZE_ERROR"
    }

    /** 0x7: the stream was refused before any processing: safe to send again, whatever the method (§8.7). */
    public object RefusedStream : H2Code {
        override val raw: Long get() = 0x7

        override fun toString(): String = "REFUSED_STREAM"
    }

    /** 0x8: the stream is no longer needed. */
    public object Cancel : H2Code {
        override val raw: Long get() = 0x8

        override fun toString(): String = "CANCEL"
    }

    /** 0x9: the field-compression context could not be kept. */
    public object CompressionError : H2Code {
        override val raw: Long get() = 0x9

        override fun toString(): String = "COMPRESSION_ERROR"
    }

    /** 0xa: the connection a CONNECT opened was reset or closed. */
    public object ConnectError : H2Code {
        override val raw: Long get() = 0xa

        override fun toString(): String = "CONNECT_ERROR"
    }

    /** 0xb: the peer sees load it will not take. */
    public object EnhanceYourCalm : H2Code {
        override val raw: Long get() = 0xb

        override fun toString(): String = "ENHANCE_YOUR_CALM"
    }

    /** 0xc: the transport's security is below what the peer requires. */
    public object InadequateSecurity : H2Code {
        override val raw: Long get() = 0xc

        override fun toString(): String = "INADEQUATE_SECURITY"
    }

    /** 0xd: the peer wants HTTP/1.1 for this request. */
    public object Http11Required : H2Code {
        override val raw: Long get() = 0xd

        override fun toString(): String = "HTTP_1_1_REQUIRED"
    }

    /** A code this library does not know; RFC 9113 §7 says to treat it as [InternalError]. */
    public class Unrecognized(
        override val raw: Long,
    ) : H2Code {
        override fun toString(): String = "Unrecognized(0x${raw.toString(16)})"
    }

    public companion object {
        /** The code for [raw]: a known one allocates nothing. */
        public fun of(raw: Long): H2Code =
            when (raw) {
                0x0L -> NoError
                0x1L -> ProtocolError
                0x2L -> InternalError
                0x3L -> FlowControlError
                0x4L -> SettingsTimeout
                0x5L -> StreamClosed
                0x6L -> FrameSizeError
                0x7L -> RefusedStream
                0x8L -> Cancel
                0x9L -> CompressionError
                0xaL -> ConnectError
                0xbL -> EnhanceYourCalm
                0xcL -> InadequateSecurity
                0xdL -> Http11Required
                else -> Unrecognized(raw)
            }
    }
}

/**
 * The rule of RFC 9113 (or RFC 7541) the bytes broke: the detail of an HTTP/2 `End.Failed.Protocol.Violation`, whose
 * code is the [H2Code] the RFC names for it. Exhaustive within this version; for logs and tests, never for retries
 * (branch on the code).
 */
@ExperimentalHttpApi
public enum class H2Rule : EndDetail {
    /** The server's preface did not start with a SETTINGS frame (§3.4). */
    PrefaceNotSettings,

    /** A frame was longer than the SETTINGS_MAX_FRAME_SIZE this side advertised (§4.2). */
    FrameTooLarge,

    /** A frame's length is not the one its type fixes: SETTINGS, PING, WINDOW_UPDATE, RST_STREAM, PRIORITY, GOAWAY (§6). */
    FrameSizeForType,

    /** A frame that needs a stream came on stream 0, or one that needs stream 0 on a stream (§6). */
    WrongStreamZero,

    /** The padding length was not less than the frame's payload (§6.1, §6.2). */
    PaddingTooLong,

    /** A frame other than CONTINUATION came inside a header block, or a CONTINUATION outside one (§6.10). */
    ExpectedContinuation,

    /** A header block passed this side's bound on one block's encoded size. */
    HeaderBlockTooLarge,

    /** The server sent PUSH_PROMISE while push was disabled (§6.6, §8.4). */
    PushDisabled,

    /** A SETTINGS value outside its range: ENABLE_PUSH not 0, MAX_FRAME_SIZE out of 2^14..2^24−1 (§6.5.2). */
    SettingValue,

    /** A SETTINGS ACK carried a payload (§6.5). */
    SettingsAckWithPayload,

    /** INITIAL_WINDOW_SIZE above 2^31−1, or a window update that would pass it (§6.9.1, §6.9.2). */
    WindowOverflow,

    /** A WINDOW_UPDATE with an increment of zero (§6.9). */
    ZeroWindowIncrement,

    /** DATA beyond the window this side granted (§6.9.1). */
    WindowExceeded,

    /** A frame on a stream this side never opened (an idle stream, or one the server would have had to start) (§5.1). */
    IdleStream,

    /** HPACK: an index outside the static and dynamic tables (RFC 7541 §2.3.3). */
    HpackIndex,

    /** HPACK: an integer or string that runs past the block, or an integer too large (RFC 7541 §5). */
    HpackTruncated,

    /** HPACK: an invalid Huffman string (RFC 7541 §5.2). */
    HpackHuffman,

    /** HPACK: a dynamic table size update above the limit, or not at the start of a block (RFC 7541 §4.2, §6.3). */
    HpackTableSize,

    /** A response's fields broke a rule of §8.2–§8.3: pseudo-fields, upper-case names, connection-specific fields. */
    MalformedFields,

    /** A response without `:status`, or with a status out of range or 101 (§8.3.2, §8.6). */
    MalformedStatus,

    /** Response content that disagrees with its Content-Length, or content where none may be (§8.1.1). */
    ContentLength,

    /** HEADERS after the final response that did not end the stream (trailers end it), or before DATA was due (§8.1). */
    UnexpectedHeaders,

    /** DATA before the final response head (§8.1). */
    UnexpectedData,

    /** The field section passed this side's SETTINGS_MAX_HEADER_LIST_SIZE or field-count bound (§6.5.2). */
    FieldSectionTooLarge,
}

/** The parts of an HTTP/2 connection a truncation or a deadline names. */
@ExperimentalHttpApi
public object H2Frame {
    /** A frame: `expectedBytes` is its header and payload. */
    public val Frame: FrameKind = FrameKind(0x4832_0001)

    /** The server's preface (a SETTINGS frame), or the ACK of ours: their wait is [H2Settings.settingsWait]. */
    public val Settings: FrameKind = FrameKind(0x4832_0002)

    /** A PING this side sent for a probe: its wait is [H2Settings.pingWait]. */
    public val Ping: FrameKind = FrameKind(0x4832_0003)

    /** This side's GOAWAY: the link did not end within [H2Settings.closeWait] of it. */
    public val GoAway: FrameKind = FrameKind(0x4832_0004)
}
