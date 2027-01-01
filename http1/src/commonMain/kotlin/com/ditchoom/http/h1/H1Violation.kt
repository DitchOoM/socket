package com.ditchoom.http.h1

import com.ditchoom.http.BadMessage
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpLimit
import com.ditchoom.http.Status
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.render

/**
 * A rule of RFC 9112 (or of RFC 9110 as HTTP/1.1 carries it) that the bytes broke: how an HTTP/1.1 connection or
 * exchange ended. HTTP/1.1 has no error codes on the wire, so these are this library's names for the rules, and the
 * [code] is the [status] a server answers before it closes. Layered by what was malformed and exhaustive: a `when` over
 * the categories, or over every leaf, needs no `else`.
 */
@ExperimentalHttpApi
public sealed class H1Violation(
    /** The status a server sends for it (RFC 9112 §2.2: 400 unless a rule names another). */
    public val status: Status,
    override val spec: SpecRef,
    override val at: FrameKind,
    override val path: String,
) : End.Violated {
    override val code: WireCode get() = status
    override val evidence: Evidence get() = Evidence.None

    override fun toString(): String = render()

    /** How a line ends. */
    public sealed class Line(
        status: Status,
        section: String,
        path: String,
    ) : H1Violation(status, SpecRef(section), H1Frame.Head, path) {
        /** A line ended in LF without CR (§2.2; the MAY to accept a bare LF is not taken). */
        public object BareLf : Line(Status.BadRequest, "RFC 9112 section 2.2", "Http1/Line/BareLf")

        /** A CR not followed by LF inside a line (§2.2). */
        public object BareCr : Line(Status.BadRequest, "RFC 9112 section 2.2", "Http1/Line/BareCr")
    }

    /** The request line or the status line. */
    public sealed class StartLine(
        status: Status,
        section: String,
        path: String,
    ) : H1Violation(status, SpecRef(section), H1Frame.Head, path) {
        /** The request line is not `method SP request-target SP HTTP-version` with single spaces (§3). */
        public object InvalidRequestLine : StartLine(Status.BadRequest, "RFC 9112 section 3", "Http1/StartLine/InvalidRequestLine")

        /** The method is not a token (§3.1). */
        public object InvalidMethod : StartLine(Status.BadRequest, "RFC 9112 section 3.1", "Http1/StartLine/InvalidMethod")

        /** The request target holds an octet a URI may not, or is not in the form its method needs (§3.2). */
        public object InvalidTarget : StartLine(Status.BadRequest, "RFC 9112 section 3.2", "Http1/StartLine/InvalidTarget")

        /** The version is not `HTTP/DIGIT.DIGIT`, case-sensitive (§2.3). */
        public object InvalidVersion : StartLine(Status.BadRequest, "RFC 9112 section 2.3", "Http1/StartLine/InvalidVersion")

        /** A major version other than 1 (RFC 9110 §15.6.6). */
        public object UnsupportedVersion : StartLine(
            Status.HttpVersionNotSupported,
            "RFC 9110 section 15.6.6",
            "Http1/StartLine/UnsupportedVersion",
        )

        /** The status line is not `HTTP-version SP 3DIGIT [SP reason-phrase]` with a code in 100–599 (§4). */
        public object InvalidStatusLine :
            StartLine(
                Status.BadGateway,
                "RFC 9112 section 4",
                "Http1/StartLine/InvalidStatusLine",
            ),
            BadMessage.Status
    }

    /** A field line of a head or a trailer section. */
    public sealed class Field(
        status: Status,
        section: String,
        path: String,
    ) : H1Violation(status, SpecRef(section), H1Frame.Head, path) {
        /** A line that starts with whitespace right after the start line (§2.2). */
        public object WhitespaceBeforeFirstField :
            Field(
                Status.BadRequest,
                "RFC 9112 section 2.2",
                "Http1/Field/WhitespaceBeforeFirstField",
            ),
            BadMessage.Header

        /** Obsolete line folding (§5.2), refused in both roles. */
        public object ObsFold : Field(Status.BadRequest, "RFC 9112 section 5.2", "Http1/Field/ObsFold"), BadMessage.Header

        /** A field name that is empty, not a token, or not followed by a colon (§5.1). */
        public object InvalidFieldName : Field(Status.BadRequest, "RFC 9112 section 5.1", "Http1/Field/InvalidFieldName"), BadMessage.Header

        /** Whitespace between a field name and its colon (§5.1: a server MUST reject it). */
        public object WhitespaceBeforeColon :
            Field(
                Status.BadRequest,
                "RFC 9112 section 5.1",
                "Http1/Field/WhitespaceBeforeColon",
            ),
            BadMessage.Header

        /** A field value with NUL or another control octet but HTAB, or DEL (RFC 9110 §5.5). */
        public object InvalidFieldValue :
            Field(
                Status.BadRequest,
                "RFC 9110 section 5.5",
                "Http1/Field/InvalidFieldValue",
            ),
            BadMessage.Header
    }

    /** The Host field of a request. */
    public sealed class Host(
        status: Status,
        section: String,
        path: String,
    ) : H1Violation(status, SpecRef(section), H1Frame.Head, path) {
        /** An HTTP/1.1 request without Host (§3.2). */
        public object MissingHost : Host(Status.BadRequest, "RFC 9112 section 3.2", "Http1/Host/MissingHost"), BadMessage.Host

        /** A request with more than one Host line (§3.2). */
        public object DuplicateHost : Host(Status.BadRequest, "RFC 9112 section 3.2", "Http1/Host/DuplicateHost"), BadMessage.Host

        /** A Host value that is not `uri-host [":" port]` (§3.2), an empty one included (also on `OPTIONS *`: refused as in HTTP/2 and HTTP/3). */
        public object InvalidHost : Host(Status.BadRequest, "RFC 9112 section 3.2", "Http1/Host/InvalidHost"), BadMessage.Host
    }

    /** What says how long the content is: every one of them a request-smuggling vector. */
    public sealed class Framing(
        status: Status,
        section: String,
        path: String,
    ) : H1Violation(status, SpecRef(section), H1Frame.Head, path) {
        /** Content-Length that is not one decimal count, or lines that disagree (§6.3 rule 5). */
        public object InvalidContentLength :
            Framing(
                Status.BadRequest,
                "RFC 9112 section 6.3",
                "Http1/Framing/InvalidContentLength",
            ),
            BadMessage.Length

        /** Both Content-Length and Transfer-Encoding (§6.3 rule 3: handled as an error, the smuggling vector CL.TE / TE.CL). */
        public object ContentLengthWithTransferEncoding :
            Framing(
                Status.BadRequest,
                "RFC 9112 section 6.3",
                "Http1/Framing/ContentLengthWithTransferEncoding",
            ),
            BadMessage.Length

        /** Transfer-Encoding in an HTTP/1.0 message (§6.1: its framing is faulty). */
        public object TransferEncodingInHttp10 :
            Framing(
                Status.BadRequest,
                "RFC 9112 section 6.1",
                "Http1/Framing/TransferEncodingInHttp10",
            ),
            BadMessage.Length

        /** A Transfer-Encoding value that is not a list of transfer codings (§6.1). */
        public object InvalidTransferEncoding :
            Framing(
                Status.BadRequest,
                "RFC 9112 section 6.1",
                "Http1/Framing/InvalidTransferEncoding",
            ),
            BadMessage.Length

        /** chunked applied more than once (§6.1). */
        public object ChunkedTwice : Framing(Status.BadRequest, "RFC 9112 section 6.1", "Http1/Framing/ChunkedTwice"), BadMessage.Length

        /** A request whose final transfer coding is not chunked (§6.3 rule 4). */
        public object ChunkedNotFinal :
            Framing(
                Status.BadRequest,
                "RFC 9112 section 6.3",
                "Http1/Framing/ChunkedNotFinal",
            ),
            BadMessage.Length

        /**
         * A CONNECT request that carries Content-Length or Transfer-Encoding (RFC 9110 §9.3.6: it has no content). Refused
         * whatever the value, so no tunnelling front-end can disagree about where the request ends.
         */
        public object ContentOnConnect :
            Framing(
                Status.BadRequest,
                "RFC 9110 section 9.3.6",
                "Http1/Framing/ContentOnConnect",
            ),
            BadMessage.Length

        /** A transfer coding other than chunked, which this library does not decode (§6.1: 501). */
        public object UnsupportedTransferCoding : Framing(
            Status.NotImplemented,
            "RFC 9112 section 6.1",
            "Http1/Framing/UnsupportedTransferCoding",
        )
    }

    /** The chunked coding of the content. */
    public sealed class Chunk(
        status: Status,
        section: String,
        path: String,
    ) : H1Violation(status, SpecRef(section), H1Frame.Chunked, path) {
        /** A chunk-size that is not `1*HEXDIG`, or is larger than 2^62 − 1 (§7.1). */
        public object InvalidChunkSize : Chunk(Status.BadRequest, "RFC 9112 section 7.1", "Http1/Chunk/InvalidChunkSize")

        /** A chunk extension that is not `;name[=token|quoted-string]` (§7.1.1). */
        public object InvalidChunkExtension : Chunk(Status.BadRequest, "RFC 9112 section 7.1.1", "Http1/Chunk/InvalidChunkExtension")

        /** Chunk data not followed by exactly CRLF (§7.1). */
        public object MissingChunkDataEnd : Chunk(Status.BadRequest, "RFC 9112 section 7.1", "Http1/Chunk/MissingChunkDataEnd")
    }

    /** A response that answers nothing asked. */
    public sealed class Response(
        status: Status,
        section: String,
        path: String,
    ) : H1Violation(status, SpecRef(section), H1Frame.Head, path) {
        /**
         * Response bytes with no request written to answer: before the request went out, or after the response before them
         * ended (RFC 9112 §9.3: responses answer requests in order). Attributing them to the next request is response
         * queue poisoning, so the client closes.
         */
        public object UnexpectedResponse : Response(Status.BadGateway, "RFC 9112 section 9.3", "Http1/Response/UnexpectedResponse")

        /** 101 Switching Protocols to a request that asked for no upgrade (RFC 9110 §15.2.2). */
        public object UnrequestedSwitch : Response(Status.BadGateway, "RFC 9110 section 15.2.2", "Http1/Response/UnrequestedSwitch")
    }
}

/** HTTP/1.1's own [LossKind] ids, in the protocol half (`0x4831_xxxx`, "H1"): what a server waited for too long. */
@ExperimentalHttpApi
public object H1Loss {
    /** A whole request head ([ServerWaits.head]). */
    public val Head: LossKind = LossKind(0x4831_0001)

    /** The next bytes of a request's content ([ServerWaits.content]). */
    public val Content: LossKind = LossKind(0x4831_0002)

    /** The next bytes of a request's chunked content ([ServerWaits.content]). */
    public val Chunked: LossKind = LossKind(0x4831_0003)
}

/**
 * What a server answers to a request that failed as [failed] says: the violation's own status; 414 for a request line
 * over the head bound, 431 for a head over its bounds, 413 for a chunk line over its bound; 408 for a request not
 * received in time; 500 when our own code threw.
 */
@ExperimentalHttpApi
public fun answerFor(failed: End.Broke): Status =
    when (failed) {
        is H1Violation -> failed.status
        is End.Overrun ->
            when (failed.which) {
                HttpLimit.ChunkLineBytes -> Status.ContentTooLarge
                HttpLimit.RequestLineBytes -> Status.UriTooLong
                else -> Status.RequestHeaderFieldsTooLarge
            }
        is End.Lost ->
            when (failed.why) {
                H1Loss.Head, H1Loss.Content, H1Loss.Chunked -> Status.RequestTimeout
                else -> Status.BadRequest
            }
        is End.Violated, is End.Truncated -> Status.BadRequest
        is End.Threw -> Status.InternalServerError
    }

// Violations by code, for failures recorded as an Int and built only when asked for.
internal val violations: Array<H1Violation> =
    arrayOf(
        H1Violation.Line.BareLf,
        H1Violation.Line.BareCr,
        H1Violation.StartLine.InvalidRequestLine,
        H1Violation.StartLine.InvalidMethod,
        H1Violation.StartLine.InvalidTarget,
        H1Violation.StartLine.InvalidVersion,
        H1Violation.StartLine.UnsupportedVersion,
        H1Violation.StartLine.InvalidStatusLine,
        H1Violation.Field.WhitespaceBeforeFirstField,
        H1Violation.Field.ObsFold,
        H1Violation.Field.InvalidFieldName,
        H1Violation.Field.WhitespaceBeforeColon,
        H1Violation.Field.InvalidFieldValue,
        H1Violation.Host.MissingHost,
        H1Violation.Host.DuplicateHost,
        H1Violation.Host.InvalidHost,
        H1Violation.Framing.InvalidContentLength,
        H1Violation.Framing.ContentLengthWithTransferEncoding,
        H1Violation.Framing.TransferEncodingInHttp10,
        H1Violation.Framing.InvalidTransferEncoding,
        H1Violation.Framing.ChunkedTwice,
        H1Violation.Framing.ChunkedNotFinal,
        H1Violation.Framing.UnsupportedTransferCoding,
        H1Violation.Chunk.InvalidChunkSize,
        H1Violation.Chunk.InvalidChunkExtension,
        H1Violation.Chunk.MissingChunkDataEnd,
        H1Violation.Response.UnexpectedResponse,
        H1Violation.Response.UnrequestedSwitch,
        H1Violation.Framing.ContentOnConnect,
    )

internal object V {
    const val BARE_LF = 0
    const val BARE_CR = 1
    const val REQUEST_LINE = 2
    const val METHOD = 3
    const val TARGET = 4
    const val VERSION = 5
    const val UNSUPPORTED_VERSION = 6
    const val STATUS_LINE = 7
    const val WS_FIRST_FIELD = 8
    const val OBS_FOLD = 9
    const val FIELD_NAME = 10
    const val WS_COLON = 11
    const val FIELD_VALUE = 12
    const val MISSING_HOST = 13
    const val DUPLICATE_HOST = 14
    const val INVALID_HOST = 15
    const val CONTENT_LENGTH = 16
    const val CL_AND_TE = 17
    const val TE_HTTP10 = 18
    const val TE_INVALID = 19
    const val CHUNKED_TWICE = 20
    const val CHUNKED_NOT_FINAL = 21
    const val TE_UNSUPPORTED = 22
    const val CHUNK_SIZE = 23
    const val CHUNK_EXT = 24
    const val CHUNK_DATA_END = 25
    const val UNEXPECTED_RESPONSE = 26
    const val UNREQUESTED_SWITCH = 27
    const val CONTENT_ON_CONNECT = 28

    // Bound overruns, past the violations.
    const val OVER_HEAD_BYTES = 100
    const val OVER_FIELDS = 101
    const val OVER_CHUNK_LINE = 102
}
