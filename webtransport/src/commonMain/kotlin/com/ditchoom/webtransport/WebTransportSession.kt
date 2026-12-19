package com.ditchoom.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.Outcome
import com.ditchoom.io.Lent
import com.ditchoom.io.Resettable
import com.ditchoom.outcome.End
import kotlinx.coroutines.flow.Flow

/**
 * Why a WebTransport session ended: the application [code] and human-readable [reason]. [code] is the
 * 32-bit unsigned WebTransport session error code (draft §5; the `unsigned long` the browser's
 * `WebTransportCloseInfo.closeCode` uses), hence [UInt].
 */
data class WebTransportCloseInfo(
    val code: UInt = 0u,
    val reason: String = "",
)

/**
 * A WebTransport (RFC 9220 + draft-ietf-webtrans-http3) failure surfaced through the neutral API. The
 * typed reason is [failure] (see [WebTransportFailure]); the exception [message] is rendered from it and
 * any underlying transport error is chained as [cause]. Consumers switch on [failure] rather than parsing
 * the message. A legacy `(message, cause)` constructor is retained (folding the text into a
 * [WebTransportFailure.SessionError]) so existing callers stay source-compatible.
 */
open class WebTransportException(
    val failure: WebTransportFailure,
    cause: Throwable? = null,
) : Exception(failure.describe(), cause) {
    constructor(message: String, cause: Throwable? = null) : this(WebTransportFailure.SessionError(message), cause)
}

/**
 * A WebTransport **stream** was aborted by the peer (RESET_STREAM / STOP_SENDING) — the one type to catch
 * for "the peer aborted this stream", whether or not the platform reported the peer's code:
 *  - [WebTransportStreamException] — the abort with its WebTransport application code, and
 *  - [WebTransportStreamAbortedWithoutCodeException] — the abort the platform reported without one.
 */
sealed class WebTransportStreamAbortException(
    failure: WebTransportFailure,
    cause: Throwable?,
) : WebTransportException(failure, cause)

/**
 * The peer aborted a WebTransport stream and the platform did not report the peer's code
 * ([WebTransportFailure.StreamAbortedWithoutCode]). Only the browser raises it: Chrome errors a send
 * stream with a `NetworkError` `DOMException` when the stream's data pipe closes before its STOP_SENDING
 * notification is dispatched, and then drops that notification, so the code no longer exists anywhere the
 * page can read it. Native backends always report the code ([WebTransportStreamException]).
 */
class WebTransportStreamAbortedWithoutCodeException(
    cause: Throwable? = null,
) : WebTransportStreamAbortException(WebTransportFailure.StreamAbortedWithoutCode, cause)

/**
 * A WebTransport **stream** was aborted by the peer (RESET_STREAM / STOP_SENDING,
 * draft-ietf-webtrans-http3 §4.3) — the **platform-neutral** stream-abort signal, thrown by [write]
 * (and [ByteSink.write]) on both backings so cross-platform code catches ONE type:
 *  - native → translated from http3's stream abort (the code decoded out of the HTTP/3 error-code
 *    space), and
 *  - browser → mapped from the platform's `WebTransportError.streamErrorCode`.
 *
 * The READ side surfaces a peer reset as [com.ditchoom.outcome.End.PeerReset] (the shared
 * transport signal) on both backings; this exception is the WRITE-side counterpart, carrying the
 * [errorCode] — the WebTransport application error code, a **32-bit unsigned** value (draft §4.3; the
 * same `unsigned long` the browser's `WebTransportError.streamErrorCode` uses), hence [UInt]. Native
 * backends always resolve it (quiche surfaces its `out_error_code` on every binding — FFM, JNI and
 * cinterop, Apple included); a browser abort that arrives without `streamErrorCode` is the sibling
 * [WebTransportStreamAbortedWithoutCodeException] instead — no "unknown code" sentinel.
 */
class WebTransportStreamException(
    val errorCode: UInt,
    cause: Throwable? = null,
) : WebTransportStreamAbortException(WebTransportFailure.StreamAborted(errorCode), cause)

/**
 * An established WebTransport session (RFC 9220 + draft-ietf-webtrans-http3) — **platform-neutral**.
 *
 * This is the one type common code names. It is backed by:
 *  - jvm / android / native → an Extended-CONNECT session over [com.ditchoom.socket.http3] (real QUIC), and
 *  - the browser            → the platform's `WebTransport` object (HTTP/3 done inside the browser).
 *
 * Both backings expose the same capabilities — streams + datagrams + graceful close — so neither is a
 * throwing stub. Native-only *power* (many sessions over one HTTP/3 connection) is not on this
 * interface; it lives in the HTTP/3 module (`connectHttp3` with `Http3Connection.connectWebTransport`).
 *
 * ### Streams and datagrams are read in place
 * A WebTransport stream is just a stream, and nothing a stream or the session receives is handed out to keep:
 *  - **bidirectional** → [WebTransportBidi],
 *  - **outgoing unidirectional** → [WebTransportOut],
 *  - **incoming unidirectional** → [WebTransportIn],
 *  - **datagrams** → [receiveDatagram].
 *
 * Reads lend the bytes to a block ([WebTransportIn.read], [receiveDatagram]): valid only while it runs, `copy()` keeps them,
 * `retain()` keeps them without a copy where the backing can let them go. The native backing lends them from QUIC's own
 * memory; the browser backing lends the `Uint8Array` the page received, the one copy of a JavaScript boundary.
 */
interface WebTransportSession {
    /** True once the session has ended (locally via [close] or because the peer closed it). */
    val isClosed: Boolean

    /** Non-null once the session has ended; null while open. */
    val closeInfo: WebTransportCloseInfo?

    /**
     * Suspends until the session ends, returning the close code and reason. A session that ended without a close
     * (a lost connection, a reset or a violation) answers code 0 and no reason, the same as a clean close: use
     * [awaitEnd] to tell them apart.
     */
    suspend fun awaitClosed(): WebTransportCloseInfo

    /**
     * Suspends until the session ends, returning how: [End.PeerClosed] or [End.WeClosed] for a close with a code,
     * [End.PeerReset] when the peer reset the session, [End.Lost], [End.Violated] or [End.Threw] when nobody closed it.
     */
    suspend fun awaitEnd(): End

    /** Open a bidirectional WebTransport stream (draft §4.2). */
    suspend fun openBidiStream(): WebTransportBidi

    /** Open an outgoing unidirectional WebTransport stream (draft §4.1). */
    suspend fun openUniStream(): WebTransportOut

    /** Peer-initiated bidirectional streams (draft §4.2). */
    val incomingBidiStreams: Flow<WebTransportBidi>

    /** Peer-initiated unidirectional (receive-only) streams (draft §4.1). */
    val incomingUniStreams: Flow<WebTransportIn>

    /**
     * Send a WebTransport datagram (draft §4.4) carrying [payload]'s remaining bytes (zero-copy; the
     * caller retains ownership). Unreliable, like the underlying QUIC DATAGRAM frame.
     *
     * Available on every platform with a WebTransport backing — JVM/Android, Linux, macOS and iOS
     * (quiche carries datagrams and HTTP/3's inbound streams together), and the browser — provided
     * QUIC datagrams are enabled on the connection. tvOS/watchOS have no QUIC engine, so a session
     * never opens there.
     */
    suspend fun sendDatagram(payload: ReadBuffer)

    /**
     * Waits for the next inbound WebTransport datagram (draft §4.4) and runs [block] on its payload, answering its value. The
     * payload is lent: valid only while [block] runs ([Lent.copy] keeps it). Unreliable: the oldest queued datagram is dropped
     * under pressure. The failure is the [com.ditchoom.outcome.End] the session came to; a session with one datagram reader at
     * a time throws [WebTransportException] to a second.
     */
    suspend fun <R> receiveDatagram(block: Lent.() -> R): Outcome<R>

    /**
     * Close the session gracefully with an application [code] + [reason] (draft §6). Idempotent.
     */
    suspend fun close(
        code: UInt = 0u,
        reason: String = "",
    )
}

/**
 * [WebTransportSession.receiveDatagram] again and again until the session ends, and answers how: [each] runs on every datagram
 * in turn, lent as [WebTransportSession.receiveDatagram] lends it.
 */
suspend inline fun WebTransportSession.receiveEachDatagram(each: Lent.() -> Unit): com.ditchoom.outcome.Failure {
    while (true) receiveDatagram(each).fold({ }, { return it })
}
