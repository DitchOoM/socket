package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.Authority
import com.ditchoom.http.Status
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.PROTOCOL_WAIT
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.io.Deadline
import com.ditchoom.io.Lent
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Value
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.sansio.Fields
import kotlin.jvm.JvmInline

/** A client's ask for one WebTransport session: the Extended CONNECT's target and what it offers. */
class WebTransportRequest(
    /** The host the session is asked of, sent as `:authority`. */
    val authority: Authority,
    val path: String = "/",
    /** Offered in `WT-Available-Protocols`, in preference order; empty offers none. */
    val subprotocols: List<String> = emptyList(),
    /** Extra request fields, sent after the pseudo-headers. A Host among them is not sent: [authority] is the host. */
    val headers: Fields = Fields.Empty,
    /** How the session's received datagrams reach the application. */
    val datagrams: WebTransportDatagramDelivery = WebTransportDatagramDelivery.Queued,
    /**
     * How long the server's answer to the CONNECT may take once it was sent, in all, whatever interim heads or parts of a head come meanwhile: past
     * it the stream is reset and the connect is [WebTransportConnectFailure.DeadlinePassed]. Fifteen seconds by default, as the openers of HTTP
     * tunnels have. A wait of its own: it follows neither the connect limit nor the read policy of the `TransportConfig`.
     * [Deadline.UntilClosed] waits for as long as the connection is open.
     */
    val answerWait: Deadline = Deadline.Within(PROTOCOL_WAIT),
)

/** How a session's received datagrams reach the application. */
sealed interface WebTransportDatagramDelivery {
    /** Copied into the session's bounded queue and read with [SessionDatagrams.Queued.receive] or `receiveEach`. */
    data object Queued : WebTransportDatagramDelivery

    /**
     * Lent to [receiver] on the connection's datagram reader, with no copy: it must not suspend, block or keep the bytes.
     * The datagram's bytes are the receiver's `this`, valid only while it runs; a use after, a later datagram's included,
     * throws [com.ditchoom.io.LentAfterScope]. The session's datagrams are then [SessionDatagrams.Direct], which only send.
     */
    @Value
    class Direct(
        val receiver: WebTransportDatagramReceiver,
    ) : WebTransportDatagramDelivery
}

/**
 * What a [WebTransportDatagramDelivery.Direct] session's datagrams are lent to: `Direct { handle(readInt()) }`. The bytes are the
 * lambda's receiver. A function type here would box the [Lent] on each call where there is no escape analysis (C1, Android's
 * interpreter, Kotlin/Native); a member does not, so a datagram costs no allocation anywhere.
 */
fun interface WebTransportDatagramReceiver {
    /** [this] datagram, lent until this returns; it must not suspend, block or keep the bytes. */
    fun Lent.onDatagram()
}

/** A session's id: the id of the stream its CONNECT went on. */
@JvmInline
value class WebTransportSessionId(
    val connectStream: QuicStreamId,
)

/** What both ends settled for a session when it was established. */
class WebTransportFacts internal constructor(
    val id: WebTransportSessionId,
    val version: WebTransportVersion,
    val subprotocol: WebTransportSubprotocol,
) {
    override fun toString(): String = "WebTransportFacts(${id.connectStream}, $version, $subprotocol)"
}

/** What [Http3Connection.connectWebTransport] came to: the session (or its block's value), or why there is none. */
sealed interface WebTransportConnect<out T> {
    /** The session was established, as [facts] says; [value] is the session, or what the block made of it. */
    @Value
    class Established<out T>(
        val value: T,
        val facts: WebTransportFacts,
    ) : WebTransportConnect<T> {
        override fun toString(): String = "Established($facts)"
    }

    /** No session came of the call. */
    sealed interface NotEstablished : WebTransportConnect<Nothing>

    /** Nothing was sent, for [refusal]. */
    @Value
    class Refused(
        val refusal: WebTransportRefusal,
    ) : NotEstablished

    /**
     * An interceptor of the connection's config ([com.ditchoom.transport.TransportConfig.withInterceptor]) answered with [failure]
     * of its own: no CONNECT came of the call, and no session.
     */
    @Value
    class Intercepted(
        val failure: Failure,
    ) : NotEstablished

    /** The CONNECT was sent and no session came of it, for [failure]. */
    @Value
    class Failed(
        val failure: WebTransportConnectFailure,
    ) : NotEstablished
}

/** Why a client sent no CONNECT. */
sealed interface WebTransportRefusal {
    /** This connection was made with [WebTransportUse.Off]. */
    data object NotEnabledLocally : WebTransportRefusal

    /** The server's SETTINGS or transport parameters lack every one of [missing]. */
    @Value
    class PeerLacks(
        val missing: Set<WebTransportRequirement>,
    ) : WebTransportRefusal

    /** [open] sessions are open on the connection and neither end's limit allows another. */
    @Value
    class SessionLimit(
        val open: UInt,
    ) : WebTransportRefusal

    /** The server sent GOAWAY: a new session needs a new connection. */
    data object ConnectionGoingAway : WebTransportRefusal

    /** The server's SETTINGS did not arrive within the connection's read deadline. */
    data object SettingsDeadlinePassed : WebTransportRefusal

    /** An offered subprotocol, [name], has a character a Structured Field String cannot carry. */
    @Value
    class SubprotocolUnencodable(
        val name: String,
    ) : WebTransportRefusal

    /** The connection ended, as [end] says. */
    @Value
    class ConnectionEnded(
        val end: QuicConnectionEnd,
    ) : WebTransportRefusal
}

/** Why a CONNECT that was sent made no session. */
sealed interface WebTransportConnectFailure {
    /** The server answered [status], not 2xx, with [headers]. */
    @Value
    class Rejected(
        val status: Status,
        val headers: Fields,
    ) : WebTransportConnectFailure

    /** The server chose [answered], which was not offered; the session was closed with `WT_ALPN_ERROR`. */
    @Value
    class SubprotocolMismatch(
        val answered: String,
    ) : WebTransportConnectFailure

    /** The server reset the CONNECT stream with the HTTP/3 error [code] before answering. */
    @Value
    class StreamReset(
        val code: Long,
    ) : WebTransportConnectFailure

    /**
     * The server reset the CONNECT stream with `H3_REQUEST_REJECTED` on each of [attempts] CONNECTs, the last of them
     * after every session this connection ended had finished: the peer's session limit is reached.
     */
    @Value
    class PeerSessionLimit(
        val attempts: Int,
    ) : WebTransportConnectFailure

    /** The server's answer broke HTTP/3's rules, as [violation] says. */
    @Value
    class MalformedResponse(
        val violation: Http3Violation,
    ) : WebTransportConnectFailure

    /** No answer came within the connection's read deadline; the CONNECT stream was reset. */
    data object DeadlinePassed : WebTransportConnectFailure

    /** The connection ended before the answer, as [end] says. */
    @Value
    class ConnectionEnded(
        val end: QuicConnectionEnd,
    ) : WebTransportConnectFailure
}
