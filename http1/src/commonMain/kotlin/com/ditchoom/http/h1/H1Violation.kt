package com.ditchoom.http.h1

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpLimit
import com.ditchoom.http.Status
import com.ditchoom.sansio.End

/**
 * A rule of RFC 9112 (or of RFC 9110 as HTTP/1.1 carries it) that the bytes broke: the code of an HTTP/1.1
 * [End.Failed.Protocol.Violation]. Exhaustive: HTTP/1.1 has no error codes on the wire, so these are this library's
 * names for the rules, and a `when` over them needs no `else`. [status] is what a server answers before it closes.
 */
@ExperimentalHttpApi
public sealed interface H1Violation {
    /** The status a server sends for it (RFC 9112 §2.2: 400 unless a rule names another). */
    public val status: Status

    /** A line ended in LF without CR (§2.2; the MAY to accept a bare LF is not taken). */
    public object BareLf : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "BareLf"
    }

    /** A CR not followed by LF inside a line (§2.2). */
    public object BareCr : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "BareCr"
    }

    /** The request line is not `method SP request-target SP HTTP-version` with single spaces (§3). */
    public object InvalidRequestLine : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "InvalidRequestLine"
    }

    /** The method is not a token (§3.1). */
    public object InvalidMethod : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "InvalidMethod"
    }

    /** The request target holds an octet a URI may not, or is not in the form its method needs (§3.2). */
    public object InvalidTarget : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "InvalidTarget"
    }

    /** The version is not `HTTP/DIGIT.DIGIT`, case-sensitive (§2.3). */
    public object InvalidVersion : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "InvalidVersion"
    }

    /** A major version other than 1 (RFC 9110 §15.6.6). */
    public object UnsupportedVersion : H1Violation {
        override val status: Status get() = Status.HttpVersionNotSupported

        override fun toString(): String = "UnsupportedVersion"
    }

    /** The status line is not `HTTP-version SP 3DIGIT [SP reason-phrase]` with a code in 100–599 (§4). */
    public object InvalidStatusLine : H1Violation {
        override val status: Status get() = Status.BadGateway

        override fun toString(): String = "InvalidStatusLine"
    }

    /** A line that starts with whitespace right after the start line (§2.2). */
    public object WhitespaceBeforeFirstField : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "WhitespaceBeforeFirstField"
    }

    /** Obsolete line folding (§5.2), refused in both roles. */
    public object ObsFold : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "ObsFold"
    }

    /** A field name that is empty, not a token, or not followed by a colon (§5.1). */
    public object InvalidFieldName : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "InvalidFieldName"
    }

    /** Whitespace between a field name and its colon (§5.1: a server MUST reject it). */
    public object WhitespaceBeforeColon : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "WhitespaceBeforeColon"
    }

    /** A field value with NUL or another control octet but HTAB, or DEL (RFC 9110 §5.5). */
    public object InvalidFieldValue : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "InvalidFieldValue"
    }

    /** An HTTP/1.1 request without Host (§3.2). */
    public object MissingHost : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "MissingHost"
    }

    /** A request with more than one Host line (§3.2). */
    public object DuplicateHost : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "DuplicateHost"
    }

    /** A Host value that is not `uri-host [":" port]` (§3.2). */
    public object InvalidHost : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "InvalidHost"
    }

    /** Content-Length that is not one decimal count, or lines that disagree (§6.3 rule 5). */
    public object InvalidContentLength : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "InvalidContentLength"
    }

    /** Both Content-Length and Transfer-Encoding (§6.3 rule 3: handled as an error, the smuggling vector CL.TE / TE.CL). */
    public object ContentLengthWithTransferEncoding : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "ContentLengthWithTransferEncoding"
    }

    /** Transfer-Encoding in an HTTP/1.0 message (§6.1: its framing is faulty). */
    public object TransferEncodingInHttp10 : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "TransferEncodingInHttp10"
    }

    /** A Transfer-Encoding value that is not a list of tokens (RFC 9110 §10.1.4). */
    public object InvalidTransferEncoding : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "InvalidTransferEncoding"
    }

    /** chunked applied more than once (§6.1). */
    public object ChunkedTwice : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "ChunkedTwice"
    }

    /** A request whose final transfer coding is not chunked (§6.3 rule 4). */
    public object ChunkedNotFinal : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "ChunkedNotFinal"
    }

    /** A transfer coding other than chunked, which this library does not decode (§6.1: 501). */
    public object UnsupportedTransferCoding : H1Violation {
        override val status: Status get() = Status.NotImplemented

        override fun toString(): String = "UnsupportedTransferCoding"
    }

    /** A chunk-size that is not `1*HEXDIG`, or is larger than 2^62 − 1 (§7.1). */
    public object InvalidChunkSize : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "InvalidChunkSize"
    }

    /** A chunk extension that is not `;name[=token|quoted-string]` (§7.1.1). */
    public object InvalidChunkExtension : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "InvalidChunkExtension"
    }

    /** Chunk data not followed by exactly CRLF (§7.1). */
    public object MissingChunkDataEnd : H1Violation {
        override val status: Status get() = Status.BadRequest

        override fun toString(): String = "MissingChunkDataEnd"
    }

    /**
     * Response bytes with no request written to answer: before the request went out, or after the response before them
     * ended (RFC 9112 §9.3: responses answer requests in order). Attributing them to the next request is response
     * queue poisoning, so the client closes.
     */
    public object UnexpectedResponse : H1Violation {
        override val status: Status get() = Status.BadGateway

        override fun toString(): String = "UnexpectedResponse"
    }

    /** 101 Switching Protocols to a request that asked for no upgrade (RFC 9110 §15.2.2). */
    public object UnrequestedSwitch : H1Violation {
        override val status: Status get() = Status.BadGateway

        override fun toString(): String = "UnrequestedSwitch"
    }
}

/**
 * What a server answers to a request that failed as [failed] says: the violation's own status; 414 for a request line
 * over the head bound, 431 for a head over its bounds, 413 for a chunk line over its bound; 408 for a request not
 * received in time.
 */
@ExperimentalHttpApi
public fun answerFor(failed: End.Failed<H1Violation>): Status =
    when (failed) {
        is End.Failed.Protocol.Violation -> failed.code.status
        is End.Failed.Bound.Overrun ->
            when (failed.which) {
                HttpLimit.ChunkLineBytes -> Status.ContentTooLarge
                HttpLimit.RequestLineBytes -> Status.UriTooLong
                else -> Status.RequestHeaderFieldsTooLarge
            }
        is End.Failed.Bound.Deadline -> Status.RequestTimeout
        else -> Status.BadRequest
    }

// Violations by code, for failures recorded as an Int and built only when asked for.
internal val violations: Array<H1Violation> =
    arrayOf(
        H1Violation.BareLf,
        H1Violation.BareCr,
        H1Violation.InvalidRequestLine,
        H1Violation.InvalidMethod,
        H1Violation.InvalidTarget,
        H1Violation.InvalidVersion,
        H1Violation.UnsupportedVersion,
        H1Violation.InvalidStatusLine,
        H1Violation.WhitespaceBeforeFirstField,
        H1Violation.ObsFold,
        H1Violation.InvalidFieldName,
        H1Violation.WhitespaceBeforeColon,
        H1Violation.InvalidFieldValue,
        H1Violation.MissingHost,
        H1Violation.DuplicateHost,
        H1Violation.InvalidHost,
        H1Violation.InvalidContentLength,
        H1Violation.ContentLengthWithTransferEncoding,
        H1Violation.TransferEncodingInHttp10,
        H1Violation.InvalidTransferEncoding,
        H1Violation.ChunkedTwice,
        H1Violation.ChunkedNotFinal,
        H1Violation.UnsupportedTransferCoding,
        H1Violation.InvalidChunkSize,
        H1Violation.InvalidChunkExtension,
        H1Violation.MissingChunkDataEnd,
        H1Violation.UnexpectedResponse,
        H1Violation.UnrequestedSwitch,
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

    // Bound overruns, past the violations.
    const val OVER_HEAD_BYTES = 100
    const val OVER_FIELDS = 101
    const val OVER_CHUNK_LINE = 102
}
