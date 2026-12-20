package com.ditchoom.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.BidiStreams
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.UniStreams
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome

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
 * the message.
 */
open class WebTransportException(
    val failure: WebTransportFailure,
    cause: Throwable? = null,
) : Exception(failure.describe(), cause)

/**
 * An established WebTransport session (RFC 9220 + draft-ietf-webtrans-http3) — **platform-neutral**.
 *
 * This is the one type common code names. It is backed by:
 *  - jvm / android / native → an Extended-CONNECT session over HTTP/3 on QUIC (the `http3` module implements it and dials it), and
 *  - the browser            → the platform's `WebTransport` object (HTTP/3 done inside the browser).
 *
 * Both backings expose the same capabilities — streams + datagrams + graceful close — so neither is a throwing stub.
 *
 * ### Streams
 * A session opens and accepts streams as a QUIC connection does, with the same verbs of every carrier that has them:
 *  - **bidirectional** → [BidiStreams]: [open], [acceptEach], each a [WebTransportStream],
 *  - **unidirectional** → [UniStreams]: [openUni] (a [WebTransportSendStream]), [acceptUniEach] (a [WebTransportReceiveStream]).
 * A stream the peer opened lives as long as the block of the `acceptEach` that was handed it. Every stream of a session
 * answers a write or read after the session's end with that end. A WebTransport stream is never an `Arrival.Early`: a session
 * exists only after its CONNECT was answered, which a server does once the handshake is confirmed.
 *
 * Reads lend the bytes to a block ([com.ditchoom.io.ReceiveStream]'s `read`, `readEach`): valid only while it runs, `copy()` keeps
 * them. Datagrams are read the same way ([receiveDatagram]).
 */
@ExperimentalIoApi
interface WebTransportSession :
    BidiStreams<WebTransportStream>,
    UniStreams<WebTransportSendStream, WebTransportReceiveStream> {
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
suspend fun WebTransportSession.receiveEachDatagram(each: Lent.() -> Unit): com.ditchoom.outcome.Failure {
    while (true) receiveDatagram(each).fold({ }, { return it })
}
