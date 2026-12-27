package com.ditchoom.webtransport

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Status
import com.ditchoom.http.kindOf
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.End
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Value
import com.ditchoom.outcome.Wait
import com.ditchoom.transport.PlatformDetail

/**
 * Why no WebTransport session was made (RFC 9220, draft-ietf-webtrans-http3), what a [WebTransportRejected] holds. Every engine
 * answers with one of these: the HTTP/3 one and the browser's. What a server's answer to an offer came to is the group [Offer].
 */
@ExperimentalIoApi
@OptIn(ExperimentalHttpApi::class, InternalHttpApi::class)
sealed interface WebTransportFailure {
    /** What to do about it, and what to say. */
    val kind: FailureKind

    /** A human-readable diagnostic built from this failure's typed fields. */
    fun describe(): String

    /** WebTransport was not enabled locally (no options at bootstrap) — a local misconfiguration. */
    data object NotEnabledLocally : WebTransportFailure {
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun describe(): String = "WebTransport is not enabled on this connection"
    }

    /**
     * The config has a [com.ditchoom.transport.DialCheck], and a browser dials by itself without saying which address, so the check
     * cannot be asked: nothing was dialled.
     */
    data object DialCheckNotPossible : WebTransportFailure {
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun describe(): String = "a browser does not say which address it dials, so the config's dial check cannot be asked"
    }

    /**
     * The options pin the server's certificate, and the connection the session was to open on was made before: a pin is checked in the
     * handshake, so it cannot be asked any more. Nothing was sent.
     */
    data object PinsAfterTheHandshake : WebTransportFailure {
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun describe(): String = "the certificate pins cannot be checked: the connection was made before"
    }

    /** The peer did not advertise WebTransport support, a structural capability gap on the far end: [missing] names what its settings lack. */
    @Value
    class PeerDoesNotSupport(
        val missing: PlatformDetail,
    ) : WebTransportFailure {
        override val kind: FailureKind get() = FailureKind.declined

        override fun describe(): String = "the peer did not advertise WebTransport support" + missing.suffix()
    }

    /**
     * The server rejected the session-establishing request with a non-2xx HTTP [status] (RFC 9220). The
     * [status] is first-class so a consumer can distinguish e.g. a `401` auth rejection from a `404`
     * unknown path without parsing the message. (Browser backings may not surface an HTTP status for a
     * rejected connect — see [WebTransportFailure.PlatformFailed] / the backing's mapping notes.)
     */
    @Value
    class ConnectRejected(
        val status: Status,
    ) : WebTransportFailure {
        override val kind: FailureKind get() = kindOf(status, Wait.Unstated)

        override fun describe(): String = "WebTransport session was rejected with status ${status.code}"
    }

    /**
     * The server keeps one session per connection and rejected the next CONNECT (`H3_REQUEST_REJECTED`) on each of
     * [attempts] tries, though every session this client ended had finished: the peer's session limit is reached.
     */
    @Value
    class PeerSessionLimit(
        val attempts: Int,
    ) : WebTransportFailure {
        override val kind: FailureKind get() = FailureKind.busy

        override fun describe(): String = "the peer's WebTransport session limit is reached ($attempts CONNECTs rejected)"
    }

    /** [open] sessions are open on the connection and neither end's limit allows another. */
    @Value
    class SessionLimitReached(
        val open: UInt,
    ) : WebTransportFailure {
        override val kind: FailureKind get() = FailureKind.busy

        override fun describe(): String = "the connection's session limit is reached with $open open"
    }

    /** The server sent GOAWAY: a new session needs a new connection. */
    data object ConnectionGoingAway : WebTransportFailure {
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun describe(): String = "the connection is going away"
    }

    /** The peer's settings did not arrive within the read deadline. */
    data object SettingsDeadlinePassed : WebTransportFailure {
        override val kind: FailureKind get() = FailureKind.tooSlow

        override fun describe(): String = "the peer's settings did not arrive in time"
    }

    /** The offered subprotocol [name] has a character a Structured Field String cannot carry. */
    @Value
    class SubprotocolUnencodable(
        val name: String,
    ) : WebTransportFailure {
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun describe(): String = "the subprotocol cannot be encoded: $name"
    }

    /** The server chose the subprotocol [answered], which was not offered. */
    @Value
    class SubprotocolMismatch(
        val answered: String,
    ) : WebTransportFailure {
        override val kind: FailureKind get() = FailureKind.peerBroken

        override fun describe(): String = "the server answered a subprotocol not offered: $answered"
    }

    /** The server reset the CONNECT stream with the HTTP/3 error [code] before answering. */
    @Value
    class ConnectStreamReset(
        val code: Long,
    ) : WebTransportFailure {
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun describe(): String = "the CONNECT stream was reset with code $code"
    }

    /** The CONNECT answer broke HTTP/3's rules; [violation] is the transport's rendering of which. */
    @Value
    class MalformedConnectResponse(
        val violation: PlatformDetail,
    ) : WebTransportFailure {
        override val kind: FailureKind get() = FailureKind.peerBroken

        override fun describe(): String = "the CONNECT response was malformed" + violation.suffix()
    }

    /** No CONNECT answer came within the read deadline. */
    data object ConnectDeadlinePassed : WebTransportFailure {
        override val kind: FailureKind get() = FailureKind.tooSlow

        override fun describe(): String = "the CONNECT response did not arrive in time"
    }

    /** The connection ended; [end] is the transport's rendering of how, and [kind] is that end's own. */
    @Value
    class ConnectionEnded(
        val end: PlatformDetail,
        override val kind: FailureKind,
    ) : WebTransportFailure {
        override fun describe(): String = "the connection ended" + end.suffix()
    }

    /**
     * A platform failed with [detail] (a browser's `WebTransportError` text, the connect that failed) and gave nothing the cases above name.
     * The one place a platform's words reach this type, diagnostic only.
     */
    @Value
    class PlatformFailed(
        val detail: PlatformDetail,
    ) : WebTransportFailure {
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun describe(): String = detail.textOr("WebTransport failed")
    }

    /** What a server's answer to a [WebTransportOffer] came to when it was not taken: no session came of it. */
    sealed interface Offer : WebTransportFailure {
        /** The offer was answered before: nothing was sent. */
        data object AlreadyAnswered : Offer {
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun describe(): String = "the offer was answered before"
        }

        /** The answer chose the subprotocol [name], which the client did not offer. Nothing was sent, and the offer is still open. */
        @Value
        class SubprotocolNotOffered(
            val name: String,
        ) : Offer {
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun describe(): String = "the client did not offer the subprotocol $name"
        }

        /** The answer's fields break HTTP's rules, as [violation] says. Nothing was sent, and the offer is still open. */
        @Value
        class AnswerNotSendable(
            val violation: PlatformDetail,
        ) : Offer {
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun describe(): String = "the answer cannot be sent" + violation.suffix()
        }

        /** [status] refuses nothing: it is not a 4xx or 5xx. Nothing was sent, and the offer is still open. */
        @Value
        class NotAnErrorStatus(
            val status: Status,
        ) : Offer {
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun describe(): String = "an offer is refused with a 4xx or 5xx, not with ${status.code}"
        }

        /** The answer could not be written: the client reset the request, or its connection ended, as [end] says. */
        @Value
        class ClientGone(
            val end: End,
        ) : Offer {
            override val kind: FailureKind get() = end.kind

            override fun describe(): String = "the client was gone before the answer: $end"
        }
    }
}
