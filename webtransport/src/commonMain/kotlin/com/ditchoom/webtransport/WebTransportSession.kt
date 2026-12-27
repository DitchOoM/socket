package com.ditchoom.webtransport

import com.ditchoom.io.BidiStreams
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.UniStreams
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Value
import com.ditchoom.transport.InternalSocketApi

/**
 * Why a WebTransport session ended: the application [code] and human-readable [reason]. [code] is the
 * 32-bit unsigned WebTransport session error code (draft §5; the `unsigned long` the browser's
 * `WebTransportCloseInfo.closeCode` uses), hence [UInt].
 */
@Value
class WebTransportCloseInfo(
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
 * them. Datagrams are read the same way (`datagrams.receive { }`).
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalSocketApi::class)
@OptIn(InternalIoApi::class)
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
     * The session's datagrams (draft section 4.4): the one datagram endpoint every transport shares: one peer (the server or client at
     * the other end), a send that never waits and answers [Datagrams.OnePeer.send]'s `DatagramSend`, and block-scoped receives
     * (`datagrams.receiveEach { }`). Unreliable, like the underlying QUIC DATAGRAM frame: [DatagramDelivery.Deduplicated], and the
     * oldest queued datagram is dropped under pressure. Closing it ends the datagram flow only; the session goes on.
     *
     * A session always carries datagrams, so this is the endpoint and not a `DatagramNegotiation` (a QUIC connection's is, because a
     * plain QUIC connection can lack them). WebTransport over HTTP/3 requires them (draft section 4.4, with RFC 9297 section 2.1.1):
     * a session is established only when the QUIC peer's `max_datagram_frame_size` transport parameter is above 0 (RFC 9221 section 3),
     * the HTTP/3 SETTINGS_H3_DATAGRAM = 1 came from the peer, and a WebTransport setting names a version this end speaks. A connection
     * whose peer lacks one refuses the CONNECT as `WebTransportRefusal.PeerLacks`, so no session exists without datagrams (0-RTT
     * included: there is no session before the CONNECT is answered). The browser backing answers its own datagram streams.
     *
     * Available on every platform with a WebTransport backing: JVM/Android, Linux, macOS and iOS (quiche carries datagrams and
     * HTTP/3's inbound streams together), and the browser, provided QUIC datagrams are enabled on the connection. tvOS/watchOS
     * have no QUIC engine, so a session never opens there.
     */
    val datagrams: Datagrams.OnePeer

    /**
     * Close the session gracefully with an application [code] + [reason] (draft §6). Idempotent.
     */
    suspend fun close(
        code: UInt = 0u,
        reason: String = "",
    )
}
