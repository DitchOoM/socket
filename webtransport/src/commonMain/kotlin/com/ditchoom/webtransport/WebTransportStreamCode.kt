package com.ditchoom.webtransport

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.StreamCode
import com.ditchoom.outcome.CloseCode
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.Value
import com.ditchoom.outcome.checkedTo
import kotlin.jvm.JvmInline

/**
 * An application's 32-bit error code, on a session's close and on a WebTransport stream (draft-ietf-webtrans-http3-17 section 4.3, the `unsigned long` the
 * browser's `WebTransportError.streamErrorCode` is), as a QUIC stream's code is QUIC's: what a reset or stop sends, before it is
 * mapped into HTTP/3's code space (`first + n + floor(n / 0x1e)`, the mapping the HTTP/3 module owns). What a peer's arrived as is a
 * [WebTransportStreamCode]. The code the other side's read or write fails with is [end]: the application number itself.
 */
@ExperimentalIoApi
@OptIn(ExperimentalIoApi::class)
@JvmInline
value class WebTransportAppErrorCode(
    val value: UInt,
) : CloseCode,
    StreamCode {
    override val end: EndCode get() = RawCode(value.toLong())
    override val code: Long get() = value.toLong()
    override val wire: Long get() = value.toLong()

    /** An application's code has no name here: only its protocol knows one. */
    override val name: String get() = "APPLICATION"

    companion object {
        /**
         * [close] as WebTransport carries it: itself when it is one, else a [WebTransportAppErrorCode] of its number, which must be 0 to 2^32 - 1 or the
         * call is refused with [com.ditchoom.outcome.CodeOutOfRange].
         */
        fun from(close: CloseCode): WebTransportAppErrorCode =
            if (close is WebTransportAppErrorCode) close else WebTransportAppErrorCode(close.checkedTo(UInt.MAX_VALUE.toLong()).toUInt())

        /** Code 0: nothing went wrong. */
        val None: WebTransportAppErrorCode = WebTransportAppErrorCode(0u)
    }
}

/** What a peer's RESET_STREAM or STOP_SENDING carried on a session's stream: an [Application] code, or one of WebTransport's own. */
@ExperimentalIoApi
sealed interface WebTransportStreamCode {
    /** An application code inside WebTransport's slice of the HTTP/3 code space. */
    @Value
    class Application(
        val code: WebTransportAppErrorCode,
    ) : WebTransportStreamCode

    /** `WT_SESSION_GONE`: the stream's session ended. */
    data object SessionGone : WebTransportStreamCode

    /** `WT_BUFFERED_STREAM_REJECTED`: the peer would not hold the stream for a session that was not established. */
    data object BufferedStreamRejected : WebTransportStreamCode

    /** A code outside WebTransport's slice (an HTTP/3 code), or a reserved slot inside it; [wire] is the raw code. */
    @Value
    class Other(
        val wire: Long,
    ) : WebTransportStreamCode
}

/**
 * The stream error codes draft-ietf-webtrans-http3-17 section 9.5 registers for WebTransport itself, in HTTP/3's code space
 * (the codes an application sends are the `unsigned long` [WebTransportAppErrorCode], mapped in by the HTTP/3 module).
 */
@ExperimentalIoApi
object WebTransportErrorCodes {
    /** `WT_BUFFERED_STREAM_REJECTED`: a data stream with no session to join was refused. */
    const val BUFFERED_STREAM_REJECTED: Long = 0x3994bd84

    /** `WT_SESSION_GONE`: the stream's session ended. */
    const val SESSION_GONE: Long = 0x170d7b68
}

/**
 * The code as a read or write fails with it, `End.PeerReset(end)`: an application code as its number, [WebTransportStreamCode.SessionGone]
 * and [WebTransportStreamCode.BufferedStreamRejected] as the numbers [WebTransportErrorCodes] registers, and a code outside
 * WebTransport's slice as the wire number it carried.
 */
@ExperimentalIoApi
val WebTransportStreamCode.end: EndCode
    get() =
        when (this) {
            is WebTransportStreamCode.Application -> code.end
            WebTransportStreamCode.SessionGone -> RawCode(WebTransportErrorCodes.SESSION_GONE)
            WebTransportStreamCode.BufferedStreamRejected -> RawCode(WebTransportErrorCodes.BUFFERED_STREAM_REJECTED)
            is WebTransportStreamCode.Other -> RawCode(wire)
        }
