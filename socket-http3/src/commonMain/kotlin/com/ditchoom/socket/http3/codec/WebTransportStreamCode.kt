package com.ditchoom.socket.http3.codec

import kotlin.jvm.JvmInline

/** An application's 32-bit error code on a WebTransport stream, before it is mapped into HTTP/3's code space. */
@JvmInline
value class WebTransportErrorCode(
    val value: UInt,
)

/** What a peer's RESET_STREAM or STOP_SENDING carried on a session's stream. */
sealed interface WebTransportStreamCode {
    /** An application code inside WebTransport's slice of the HTTP/3 code space. */
    data class Application(
        val code: WebTransportErrorCode,
    ) : WebTransportStreamCode

    /** `WT_SESSION_GONE`: the stream's session ended. */
    data object SessionGone : WebTransportStreamCode

    /** `WT_BUFFERED_STREAM_REJECTED`: the peer would not hold the stream for a session that was not established. */
    data object BufferedStreamRejected : WebTransportStreamCode

    /** A code outside WebTransport's slice (an HTTP/3 code), or a reserved slot inside it; [wire] is the raw code. */
    data class Other(
        val wire: Long,
    ) : WebTransportStreamCode
}
