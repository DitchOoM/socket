package com.ditchoom.http.h3.webtransport

import com.ditchoom.outcome.Value
import kotlin.jvm.JvmInline

/**
 * An application's 32-bit error code on a WebTransport stream, as [com.ditchoom.quic.QuicAppErrorCode] is QUIC's:
 * what a reset or stop sends, before it is mapped into HTTP/3's code space. What a peer's arrived as is a
 * [WebTransportStreamCode].
 */
@JvmInline
value class WebTransportAppErrorCode(
    val value: UInt,
)

/** What a peer's RESET_STREAM or STOP_SENDING carried on a session's stream: an [Application] code, or one of WebTransport's own. */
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
