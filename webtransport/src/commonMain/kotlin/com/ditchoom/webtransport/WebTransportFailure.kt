package com.ditchoom.webtransport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.Value
import com.ditchoom.transport.PlatformDetail

/**
 * A typed WebTransport (RFC 9220 + draft-ietf-webtrans-http3) failure surfaced through the **neutral**
 * cross-platform API — the reason a [WebTransportException] is raised. This is the platform-neutral twin
 * of `com.ditchoom.http.h3.webtransport.WebTransportFailure`: the native backing maps the http3 failure onto one
 * of these by TYPE (never by parsing a message), and the browser backing maps the platform
 * `WebTransportError` onto one too, so common code reasons about a failure by **exhaustive `when`**.
 *
 * Kept a separate sealed type from the http3 one on purpose: the neutral module's `commonMain` has no
 * dependency on `http3` (the browser targets exclude it), the same reason [WebTransportCloseInfo]
 * is duplicated across the two modules. The adapter ([connectWebTransport]'s backings) is the single seam
 * that maps http3 → neutral.
 *
 * [describe] renders the exception message from the typed fields, so anything that reads `.message`
 * still sees the typed reason.
 */
sealed interface WebTransportFailure {
    /** A human-readable diagnostic built from this failure's typed fields (used as the exception message). */
    fun describe(): String

    /** WebTransport was not enabled locally (no options at bootstrap) — a local misconfiguration. */
    data object NotEnabledLocally : WebTransportFailure {
        override fun describe(): String = "WebTransport is not enabled on this connection"
    }

    /** The peer did not advertise WebTransport support — a structural capability gap on the far end. */
    data object PeerDoesNotSupport : WebTransportFailure {
        override fun describe(): String = "the peer did not advertise WebTransport support"
    }

    /**
     * The server rejected the session-establishing request with a non-2xx HTTP [status] (RFC 9220). The
     * [status] is first-class so a consumer can distinguish e.g. a `401` auth rejection from a `404`
     * unknown path without parsing the message. (Browser backings may not surface an HTTP status for a
     * rejected connect — see [WebTransportFailure.PlatformFailed] / the backing's mapping notes.)
     */
    @Value
    class ConnectRejected(
        val status: Int,
    ) : WebTransportFailure {
        override fun describe(): String = "WebTransport session was rejected with status $status"
    }

    /**
     * The server keeps one session per connection and rejected the next CONNECT (`H3_REQUEST_REJECTED`) on each of
     * [attempts] tries, though every session this client ended had finished: the peer's session limit is reached.
     */
    @Value
    class PeerSessionLimit(
        val attempts: Int,
    ) : WebTransportFailure {
        override fun describe(): String = "the peer's WebTransport session limit is reached ($attempts CONNECTs rejected)"
    }

    /** A datagram was sent but the underlying connection has no datagram support enabled. */
    data object DatagramsNotEnabled : WebTransportFailure {
        override fun describe(): String = "datagrams are not enabled on this WebTransport connection"
    }

    /**
     * A WebTransport **stream** was aborted by the peer (RESET_STREAM / STOP_SENDING) — carries the
     * 32-bit unsigned WebTransport application [errorCode] (draft §4.3). This is the failure behind
     * [WebTransportStreamException].
     */
    @Value
    class StreamAborted(
        val errorCode: UInt,
    ) : WebTransportFailure {
        override fun describe(): String = "WebTransport stream aborted by peer (code $errorCode)"
    }

    /**
     * A WebTransport **stream** was aborted by the peer and the platform did not report the peer's code
     * (Chrome, when a send stream's data pipe closes before its STOP_SENDING notification). This is the
     * failure behind [WebTransportStreamAbortedWithoutCodeException].
     */
    data object StreamAbortedWithoutCode : WebTransportFailure {
        override fun describe(): String = "WebTransport stream aborted by peer (code not reported by the platform)"
    }

    /** The peer's certificate was rejected while establishing the session: untrusted chain, hostname mismatch, expiry or pin mismatch. [detail] is the underlying diagnostic. */
    @Value
    class TlsBadCertificate(
        val detail: PlatformDetail,
    ) : WebTransportFailure {
        override fun describe(): String = "WebTransport TLS certificate rejected" + detail.suffix()
    }

    /** The TLS/QUIC handshake failed while establishing the session, and not for a certificate. [detail] is the underlying diagnostic. */
    @Value
    class TlsHandshakeFailed(
        val detail: PlatformDetail,
    ) : WebTransportFailure {
        override fun describe(): String = "WebTransport TLS handshake failed" + detail.suffix()
    }

    /** [open] sessions are open on the connection and neither end's limit allows another. */
    @Value
    class SessionLimitReached(
        val open: UInt,
    ) : WebTransportFailure {
        override fun describe(): String = "the connection's session limit is reached with $open open"
    }

    /** The server sent GOAWAY: a new session needs a new connection. */
    data object ConnectionGoingAway : WebTransportFailure {
        override fun describe(): String = "the connection is going away"
    }

    /** The peer's settings did not arrive within the read deadline. */
    data object SettingsDeadlinePassed : WebTransportFailure {
        override fun describe(): String = "the peer's settings did not arrive in time"
    }

    /** The offered subprotocol [name] has a character a Structured Field String cannot carry. */
    @Value
    class SubprotocolUnencodable(
        val name: String,
    ) : WebTransportFailure {
        override fun describe(): String = "the subprotocol cannot be encoded: $name"
    }

    /** The server chose the subprotocol [answered], which was not offered. */
    @Value
    class SubprotocolMismatch(
        val answered: String,
    ) : WebTransportFailure {
        override fun describe(): String = "the server answered a subprotocol not offered: $answered"
    }

    /** The server reset the CONNECT stream with the HTTP/3 error [code] before answering. */
    @Value
    class ConnectStreamReset(
        val code: Long,
    ) : WebTransportFailure {
        override fun describe(): String = "the CONNECT stream was reset with code $code"
    }

    /** The CONNECT answer broke HTTP/3's rules; [violation] is the transport's rendering of which. */
    @Value
    class MalformedConnectResponse(
        val violation: PlatformDetail,
    ) : WebTransportFailure {
        override fun describe(): String = "the CONNECT response was malformed" + violation.suffix()
    }

    /** No CONNECT answer came within the read deadline. */
    data object ConnectDeadlinePassed : WebTransportFailure {
        override fun describe(): String = "the CONNECT response did not arrive in time"
    }

    /** The connection ended; [end] is the transport's rendering of how. */
    @Value
    class ConnectionEnded(
        val end: PlatformDetail,
    ) : WebTransportFailure {
        override fun describe(): String = "the connection ended" + end.suffix()
    }

    /** The session ended; [end] is the transport's rendering of how. */
    @Value
    class SessionEnded(
        val end: PlatformDetail,
    ) : WebTransportFailure {
        override fun describe(): String = "the session ended" + end.suffix()
    }

    /** The session is not established. */
    data object SessionNotEstablished : WebTransportFailure {
        override fun describe(): String = "the session is not established"
    }

    /** A datagram of [needed] exceeds the [max] the session carries. */
    @Value
    class PayloadTooLarge(
        val needed: ByteCount,
        val max: ByteCount,
    ) : WebTransportFailure {
        override fun describe(): String = "payload of $needed exceeds $max"
    }

    /** Another datagram receive is already running. */
    data object DatagramReceiverBusy : WebTransportFailure {
        override fun describe(): String = "another datagram receive is running"
    }

    /** The close reason of [size] is over the 1024-byte limit. */
    @Value
    class CloseReasonTooLong(
        val size: ByteCount,
    ) : WebTransportFailure {
        override fun describe(): String = "close reason of $size is too long"
    }

    /** The peer's stream limit held a stream open past its deadline. */
    data object StreamOpenDeadlinePassed : WebTransportFailure {
        override fun describe(): String = "the peer's stream limit held the open past its deadline"
    }

    /** A received frame broke its rule; [frame] is the transport's rendering of which. */
    @Value
    class StreamBroken(
        val frame: PlatformDetail,
    ) : WebTransportFailure {
        override fun describe(): String = "the stream is broken" + frame.suffix()
    }

    /** The stream's sending side is finished. */
    data object StreamSendFinished : WebTransportFailure {
        override fun describe(): String = "the stream's sending side is finished"
    }

    /** The write deadline passed. */
    data object WriteDeadlinePassed : WebTransportFailure {
        override fun describe(): String = "the write deadline passed"
    }

    /** Another write is in flight on the stream. */
    data object WriterBusy : WebTransportFailure {
        override fun describe(): String = "another write is in flight on the stream"
    }

    /**
     * A platform failed with [detail] (a browser's `WebTransportError` text, the connect that failed) and gave nothing the cases above name.
     * The one place a platform's words reach this type, diagnostic only.
     */
    @Value
    class PlatformFailed(
        val detail: PlatformDetail,
    ) : WebTransportFailure {
        override fun describe(): String = detail.textOr("WebTransport failed")
    }
}
