package com.ditchoom.http.h2

import com.ditchoom.http.BadMessage
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.outcome.CodeDecoder
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.describe
import com.ditchoom.outcome.render

/**
 * An HTTP/2 error code (RFC 9113 §7): the code of every HTTP/2 `End` (RST_STREAM, GOAWAY, a violation). Exhaustive:
 * the fourteen codes the RFC defines, and [Unknown] for any other value a peer sends, so a `when` needs no `else`.
 */
@ExperimentalHttpApi
public sealed interface H2Code : WireCode {
    /** The 32-bit value on the wire. */
    override val wire: Long

    /** 0x0: not an error (a graceful GOAWAY, or a stream the server no longer needs the rest of). */
    public object NoError : H2Code {
        override val wire: Long get() = 0x0

        override val name: String get() = "NO_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x1: an unspecific protocol error. */
    public object ProtocolError : H2Code {
        override val wire: Long get() = 0x1

        override val name: String get() = "PROTOCOL_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x2: the peer failed on its own. */
    public object InternalError : H2Code {
        override val wire: Long get() = 0x2

        override val name: String get() = "INTERNAL_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x3: flow control was broken. */
    public object FlowControlError : H2Code {
        override val wire: Long get() = 0x3

        override val name: String get() = "FLOW_CONTROL_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x4: SETTINGS were not acknowledged in time. */
    public object SettingsTimeout : H2Code {
        override val wire: Long get() = 0x4

        override val name: String get() = "SETTINGS_TIMEOUT"

        override fun toString(): String = describe()
    }

    /** 0x5: a frame arrived for a stream that was already half-closed. */
    public object StreamClosed : H2Code {
        override val wire: Long get() = 0x5

        override val name: String get() = "STREAM_CLOSED"

        override fun toString(): String = describe()
    }

    /** 0x6: a frame had the wrong size. */
    public object FrameSizeError : H2Code {
        override val wire: Long get() = 0x6

        override val name: String get() = "FRAME_SIZE_ERROR"

        override fun toString(): String = describe()
    }

    /** 0x7: the stream was refused before any processing: safe to send again, whatever the method (§8.7). */
    public object RefusedStream : H2Code {
        override val wire: Long get() = 0x7

        override val name: String get() = "REFUSED_STREAM"

        override val kind: FailureKind get() = FailureKind.busy

        override fun toString(): String = describe()
    }

    /** 0x8: the stream is no longer needed. */
    public object Cancel : H2Code {
        override val wire: Long get() = 0x8

        override val name: String get() = "CANCEL"

        override fun toString(): String = describe()
    }

    /** 0x9: the field-compression context could not be kept. */
    public object CompressionError : H2Code {
        override val wire: Long get() = 0x9

        override val name: String get() = "COMPRESSION_ERROR"

        override fun toString(): String = describe()
    }

    /** 0xa: the connection a CONNECT opened was reset or closed. */
    public object ConnectError : H2Code {
        override val wire: Long get() = 0xa

        override val name: String get() = "CONNECT_ERROR"

        override fun toString(): String = describe()
    }

    /** 0xb: the peer sees load it will not take. */
    public object EnhanceYourCalm : H2Code {
        override val wire: Long get() = 0xb

        override val name: String get() = "ENHANCE_YOUR_CALM"

        override val kind: FailureKind get() = FailureKind.busy

        override fun toString(): String = describe()
    }

    /** 0xc: the transport's security is below what the peer requires. */
    public object InadequateSecurity : H2Code {
        override val wire: Long get() = 0xc

        override val name: String get() = "INADEQUATE_SECURITY"

        override val kind: FailureKind get() = FailureKind.declined

        override fun toString(): String = describe()
    }

    /** 0xd: the peer wants HTTP/1.1 for this request. */
    public object Http11Required : H2Code {
        override val wire: Long get() = 0xd

        override val name: String get() = "HTTP_1_1_REQUIRED"

        override val kind: FailureKind get() = FailureKind.declined

        override fun toString(): String = describe()
    }

    /** A code this library does not know; RFC 9113 §7 says to treat it as [InternalError]. */
    public class Unknown(
        override val wire: Long,
    ) : H2Code {
        override val name: String get() = "UNKNOWN"

        override fun toString(): String = describe()
    }

    public companion object : CodeDecoder {
        /** The code for [wire]: a known one allocates nothing. */
        override fun decode(wire: Long): H2Code =
            when (wire) {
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
                else -> Unknown(wire)
            }
    }
}

/**
 * A rule of RFC 9113 (or RFC 7541) that the bytes broke: how an HTTP/2 connection or stream ended, with the [code] the
 * RFC names for it. Layered by what was malformed and exhaustive: a `when` over the categories, or over every leaf,
 * needs no `else`. For logs and tests, never for retries.
 */
@ExperimentalHttpApi
public sealed class H2Violation(
    override val code: H2Code,
    override val spec: SpecRef,
    override val path: String,
) : End.Violated {
    override val at: FrameKind get() = H2Frame.Frame
    override val evidence: Evidence get() = Evidence.None

    override fun toString(): String = render()

    /** A frame by itself: its size, its stream, its place. */
    public sealed class Frame(
        code: H2Code,
        section: String,
        path: String,
    ) : H2Violation(code, SpecRef(section), path) {
        /** A frame was longer than the SETTINGS_MAX_FRAME_SIZE this side advertised (§4.2). */
        public object FrameTooLarge : Frame(H2Code.FrameSizeError, "RFC 9113 section 4.2", "Http2/Frame/FrameTooLarge")

        /** A frame's length is not the one its type fixes: SETTINGS, PING, WINDOW_UPDATE, RST_STREAM, PRIORITY, GOAWAY (§6). */
        public object FrameSizeForType : Frame(H2Code.FrameSizeError, "RFC 9113 section 6", "Http2/Frame/FrameSizeForType")

        /** A frame that needs a stream came on stream 0, or one that needs stream 0 on a stream (§6). */
        public object WrongStreamZero : Frame(H2Code.ProtocolError, "RFC 9113 section 6", "Http2/Frame/WrongStreamZero")

        /** A padded frame too short to hold its padding length (§6.1, §6.2). */
        public object PadLengthMissing : Frame(H2Code.FrameSizeError, "RFC 9113 section 6.1", "Http2/Frame/PadLengthMissing")

        /** The padding length was not less than the frame's payload (§6.1, §6.2). */
        public object PaddingTooLong : Frame(H2Code.ProtocolError, "RFC 9113 section 6.1", "Http2/Frame/PaddingTooLong")

        /** A frame other than CONTINUATION came inside a header block, or a CONTINUATION outside one (§6.10). */
        public object ExpectedContinuation : Frame(H2Code.ProtocolError, "RFC 9113 section 6.10", "Http2/Frame/ExpectedContinuation")

        /** A frame on a stream this side never opened (an idle stream, or one the server would have had to start) (§5.1). */
        public object IdleStream : Frame(H2Code.ProtocolError, "RFC 9113 section 5.1", "Http2/Frame/IdleStream")

        /** A frame on a stream the peer had already finished (END_STREAM) or reset, other than PRIORITY, WINDOW_UPDATE or RST_STREAM (§5.1). */
        public object StreamClosed : Frame(H2Code.StreamClosed, "RFC 9113 section 5.1", "Http2/Frame/StreamClosed")

        /** A HEADERS opened a stream with an id not above the highest one the peer opened (§5.1.1). */
        public object StreamIdOrder : Frame(H2Code.ProtocolError, "RFC 9113 section 5.1.1", "Http2/Frame/StreamIdOrder")

        /** PUSH_PROMISE came to an end that disabled push: the server sent one to a client that said no, or a client sent one at all (§6.6, §8.4). */
        public object PushDisabled : Frame(H2Code.ProtocolError, "RFC 9113 section 6.6", "Http2/Frame/PushDisabled")

        /** A header block passed this side's bound on one block's encoded size. */
        public object HeaderBlockTooLarge : Frame(H2Code.ProtocolError, "RFC 9113 section 4.3", "Http2/Frame/HeaderBlockTooLarge")
    }

    /** The connection preface and SETTINGS. */
    public sealed class Settings(
        code: H2Code,
        section: String,
        path: String,
    ) : H2Violation(code, SpecRef(section), path) {
        /** The server's preface did not start with a SETTINGS frame (§3.4). */
        public object PrefaceNotSettings : Settings(H2Code.ProtocolError, "RFC 9113 section 3.4", "Http2/Settings/PrefaceNotSettings")

        /** A SETTINGS value outside its range: ENABLE_PUSH not 0, MAX_FRAME_SIZE out of 2^14..2^24−1 (§6.5.2). */
        public object SettingValue : Settings(H2Code.ProtocolError, "RFC 9113 section 6.5.2", "Http2/Settings/SettingValue")

        /** A SETTINGS ACK carried a payload (§6.5). */
        public object SettingsAckWithPayload : Settings(
            H2Code.FrameSizeError,
            "RFC 9113 section 6.5",
            "Http2/Settings/SettingsAckWithPayload",
        )
    }

    /** Flow control. */
    public sealed class Flow(
        code: H2Code,
        section: String,
        path: String,
    ) : H2Violation(code, SpecRef(section), path) {
        /** INITIAL_WINDOW_SIZE above 2^31−1, or a window update that would pass it (§6.9.1, §6.9.2). */
        public object WindowOverflow : Flow(H2Code.FlowControlError, "RFC 9113 section 6.9.1", "Http2/Flow/WindowOverflow")

        /** DATA beyond the window this side granted (§6.9.1). */
        public object WindowExceeded : Flow(H2Code.FlowControlError, "RFC 9113 section 6.9.1", "Http2/Flow/WindowExceeded")

        /** A WINDOW_UPDATE with an increment of zero (§6.9). */
        public object ZeroWindowIncrement : Flow(H2Code.ProtocolError, "RFC 9113 section 6.9", "Http2/Flow/ZeroWindowIncrement")
    }

    /** Field compression (RFC 7541). */
    public sealed class Hpack(
        code: H2Code,
        section: String,
        path: String,
    ) : H2Violation(code, SpecRef(section), path) {
        /** HPACK: an index outside the static and dynamic tables (RFC 7541 §2.3.3). */
        public object Index : Hpack(H2Code.CompressionError, "RFC 7541 section 2.3.3", "Http2/Hpack/Index")

        /** HPACK: an integer or string that runs past the block, or an integer too large (RFC 7541 §5). */
        public object Truncated : Hpack(H2Code.CompressionError, "RFC 7541 section 5", "Http2/Hpack/Truncated")

        /** HPACK: an invalid Huffman string (RFC 7541 §5.2). */
        public object Huffman : Hpack(H2Code.CompressionError, "RFC 7541 section 5.2", "Http2/Hpack/Huffman")

        /** HPACK: a dynamic table size update above the limit, or not at the start of a block (RFC 7541 §4.2, §6.3). */
        public object TableSize : Hpack(H2Code.CompressionError, "RFC 7541 section 4.2", "Http2/Hpack/TableSize")
    }

    /**
     * A peer used up a bound this side keeps against load that costs it more than the peer (RFC 9113 §10.5): the connection ends with
     * GOAWAY(ENHANCE_YOUR_CALM), or the stream does, as each leaf says. The bounds are [H2AbuseLimits].
     */
    public sealed class Abuse(
        path: String,
    ) : H2Violation(H2Code.EnhanceYourCalm, SpecRef("RFC 9113 section 10.5"), path) {
        /** More RST_STREAMs of streams with a handler than [H2AbuseLimits.resets] allows: rapid reset (CVE-2023-44487). */
        public object RapidReset : Abuse("Http2/Abuse/RapidReset")

        /** More resets sent for the peer's malformed requests and frames than [H2AbuseLimits.resets] allows: "MadeYouReset" (CVE-2025-8671). */
        public object MadeYouReset : Abuse("Http2/Abuse/MadeYouReset")

        /** More CONTINUATION frames in one header block than [H2AbuseLimits.continuations] allows (CVE-2024-27316). */
        public object ContinuationFlood : Abuse("Http2/Abuse/ContinuationFlood")

        /** A header block spread over HEADERS and CONTINUATION grew past the bytes this side keeps for one. */
        public object ContinuationBytes : Abuse("Http2/Abuse/ContinuationBytes")

        /** A header block was not ended, or a frame that had begun was not whole, within [ServerWaits.head]. */
        public object HeadTimeout : Abuse("Http2/Abuse/HeadTimeout")

        /** More empty frames than [H2AbuseLimits.emptyFrames] allows (CVE-2019-9518). */
        public object EmptyFrames : Abuse("Http2/Abuse/EmptyFrames")

        /** More PRIORITY frames than [H2AbuseLimits.priorityFrames] allows (CVE-2019-9513). */
        public object PriorityFlood : Abuse("Http2/Abuse/PriorityFlood")

        /** A response with content to send waited [ServerWaits.write] for a window of at least [H2AbuseLimits.minDataFrame] (CVE-2019-9511). */
        public object WindowStall : Abuse("Http2/Abuse/WindowStall")

        /** The peer took no byte of what was written to it for as long as the server's `writeWait` lets it. */
        public object SendStall : Abuse("Http2/Abuse/SendStall")

        /** A peer's frames earned more RST_STREAMs than this side keeps unwritten (CVE-2019-9514). */
        public object ResetsOwed : Abuse("Http2/Abuse/ResetsOwed")
    }

    /** A message that is not well formed (a response, or a request a server read): its stream is reset, the connection runs on. */
    public sealed class Message(
        code: H2Code,
        section: String,
        path: String,
    ) : H2Violation(code, SpecRef(section), path) {
        /** A message's fields broke a rule of §8.2–§8.3: pseudo-fields (a request's mandatory set included), upper-case names, connection-specific fields. */
        public object MalformedFields :
            Message(
                H2Code.ProtocolError,
                "RFC 9113 section 8.2",
                "Http2/Message/MalformedFields",
            ),
            BadMessage.Header

        /**
         * A request's host is wrong: neither `:authority` nor Host names one, either is empty or is no `uri-host [":" port]` (a `user@` in it),
         * there are two Host fields, or Host names another host or port than `:authority` (§8.3.1, RFC 9110 §7.2). The same mistake is `Host` in
         * HTTP/1.1 and HTTP/3.
         */
        public object MalformedHost :
            Message(
                H2Code.ProtocolError,
                "RFC 9113 section 8.3.1",
                "Http2/Message/MalformedHost",
            ),
            BadMessage.Host

        /** A response without `:status`, or with a status out of range or 101 (§8.3.2, §8.6). */
        public object MalformedStatus :
            Message(
                H2Code.ProtocolError,
                "RFC 9113 section 8.3.2",
                "Http2/Message/MalformedStatus",
            ),
            BadMessage.Status

        /** Content that disagrees with its Content-Length, or content where none may be (§8.1.1). */
        public object ContentLength :
            Message(
                H2Code.ProtocolError,
                "RFC 9113 section 8.1.1",
                "Http2/Message/ContentLength",
            ),
            BadMessage.Length

        /** HEADERS after the final response that did not end the stream (trailers end it), or before DATA was due (§8.1). */
        public object UnexpectedHeaders : Message(H2Code.ProtocolError, "RFC 9113 section 8.1", "Http2/Message/UnexpectedHeaders")

        /** More streams were refused in one turn than this side keeps the RST_STREAMs of: the peer opens streams it knows it may not (§5.1.2). */
        public object TooManyRefused : Message(H2Code.EnhanceYourCalm, "RFC 9113 section 5.1.2", "Http2/Message/TooManyRefused")

        /** DATA before the final response head (§8.1). */
        public object UnexpectedData : Message(H2Code.ProtocolError, "RFC 9113 section 8.1", "Http2/Message/UnexpectedData")
    }
}

// Violations by number, for the field decoder, which records one as an Int.
internal object Rule {
    const val HPACK_INDEX = 0
    const val HPACK_TRUNCATED = 1
    const val HPACK_HUFFMAN = 2
    const val HPACK_TABLE_SIZE = 3
    const val MALFORMED_FIELDS = 4
    const val MALFORMED_STATUS = 5

    val violations: Array<H2Violation> =
        arrayOf(
            H2Violation.Hpack.Index,
            H2Violation.Hpack.Truncated,
            H2Violation.Hpack.Huffman,
            H2Violation.Hpack.TableSize,
            H2Violation.Message.MalformedFields,
            H2Violation.Message.MalformedStatus,
        )
}

/** The parts of an HTTP/2 connection a truncation names. */
@ExperimentalHttpApi
public object H2Frame {
    /** A frame: `expectedBytes` is its header and payload. */
    public val Frame: FrameKind = FrameKind(0x4832_0001)
}
