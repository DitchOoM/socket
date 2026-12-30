@file:OptIn(InternalIoApi::class, ProtocolAuthor::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Status
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.codeText
import com.ditchoom.http.h3.webtransport.underSession
import com.ditchoom.http.kindOf
import com.ditchoom.http.retryAfter
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkFailures
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import com.ditchoom.outcome.Wait
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.asEnd
import com.ditchoom.sansio.Fields

/** How a tunnel is over: [end] is what its owner and its observer are told, [owes] what this side still does to the request stream. */
internal class TunnelOver private constructor(
    val end: End,
    val owes: TunnelOwes,
) {
    override fun toString(): String = "TunnelOver($end, $owes)"

    companion object {
        /** The app closed it. */
        val Closed = TunnelOver(LinkFailures.weClosed, TunnelOwes.Finish)

        /** The connection under it closes, gracefully. */
        val ConnectionClosing = TunnelOver(End.WeFinished, TunnelOwes.Finish)

        /** This end, a proxy, saw no datagram in either direction for as long as it allows. */
        val Idle = TunnelOver(LinkFailures.idle, TunnelOwes.Finish)

        /** The coroutine that ran it was cancelled. */
        val Cancelled = weReset(Http3ErrorCode.REQUEST_CANCELLED)

        /** The peer finished the request stream: a proxy does it when it closed its socket. */
        val PeerFinished = TunnelOver(End.PeerFinished, TunnelOwes.Finish)

        /** The peer reset the request stream with [code]. */
        fun peerReset(code: QuicAppErrorCode) = TunnelOver(End.PeerReset(code), TunnelOwes.Reset(Http3ErrorCode.REQUEST_CANCELLED))

        /** This end, a proxy, has no way to the target any more: its socket is over, as [socket] says. */
        fun targetGone(socket: End) = TunnelOver(socket, TunnelOwes.Reset(Http3ErrorCode.CONNECT_ERROR))

        /** The peer broke [rule]. */
        fun violated(rule: Http3Violation) = TunnelOver(rule, TunnelOwes.Reset(rule.errorCode))

        /** The QUIC connection ended under it. */
        fun connectionEnded(end: QuicConnectionEnd) = TunnelOver(end.underSession(), TunnelOwes.Nothing)

        /** This end gives the request up with [code]. */
        fun weReset(code: Long) = TunnelOver(End.WeReset(QuicAppErrorCode(code)), TunnelOwes.Reset(code))
    }
}

/** What a tunnel's end asks this side to put on the request stream. */
internal sealed interface TunnelOwes {
    data object Finish : TunnelOwes

    /** A reset of both directions with the HTTP/3 [code]. */
    class Reset(
        val code: Long,
    ) : TunnelOwes {
        override fun toString(): String = "Reset($code)"
    }

    /** Nothing: the connection is over. */
    data object Nothing : TunnelOwes
}

/** Why no UDP tunnel was opened. */
@ExperimentalHttpApi
public sealed interface UdpTunnelNotOpened : Failure {
    /** Nothing was sent. */
    public sealed interface NotAsked : UdpTunnelNotOpened {
        /** The connection carries no QUIC datagrams: this end was made without them (`QuicClientOptions.withDatagrams`), or the proxy does not take them. */
        public data object NoQuicDatagrams : NotAsked {
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun toString(): String = "$PATH/NotAsked/NoQuicDatagrams"
        }

        /** The proxy's SETTINGS offer no extended CONNECT (RFC 9220) or no HTTP datagrams (RFC 9297): it is no UDP proxy over HTTP/3. */
        public data object ProxyLacksSupport : NotAsked {
            override val kind: FailureKind get() = FailureKind.declined

            override fun toString(): String = "$PATH/NotAsked/ProxyLacksSupport"
        }

        /** The target is an address with an interface of this device in it, which names nothing at the proxy. */
        public data object ZoneInTarget : NotAsked {
            override val kind: FailureKind get() = FailureKind.wrongCall

            override fun toString(): String = "$PATH/NotAsked/ZoneInTarget"
        }

        /** The proxy's SETTINGS did not arrive in time. */
        public data object SettingsTooLate : NotAsked {
            override val kind: FailureKind get() = FailureKind.tooSlow

            override fun toString(): String = "$PATH/NotAsked/SettingsTooLate"
        }

        /** The connection is going away: a new tunnel needs a new connection. */
        public data object GoingAway : NotAsked {
            override val kind: FailureKind get() = FailureKind.busy

            override fun toString(): String = "$PATH/NotAsked/GoingAway"
        }
    }

    /** The proxy was asked and no tunnel came of it. */
    public sealed interface NotGranted : UdpTunnelNotOpened {
        /** The proxy answered [status] with [fields]: its `proxy-status` (RFC 9209) may say why. */
        @Value
        public class Refused(
            public val status: Status,
            public val fields: Fields,
        ) : NotGranted {
            override val kind: FailureKind get() = kindOf(status, waitOf(fields.retryAfter()))

            override fun toString(): String = "$PATH/NotGranted/Refused(${status.code})"
        }

        /** The proxy reset the request with the HTTP/3 error [code]. */
        @Value
        public class Reset(
            public val code: Long,
        ) : NotGranted {
            override val kind: FailureKind get() = FailureKind.declined

            override fun toString(): String = "$PATH/NotGranted/Reset(${codeText(code)})"
        }

        /** The proxy's answer broke HTTP's rules, as [violation] says. */
        @Value
        public class Malformed(
            public val violation: Http3Violation,
        ) : NotGranted {
            override val kind: FailureKind get() = violation.kind

            override fun toString(): String = "$PATH/NotGranted/Malformed($violation)"
        }

        /** The proxy answered 2xx in a form no tunnel is granted in (RFC 9297 section 3.2): status 204, 205 or 206, or with [field], a field of content. */
        @Value
        public class WithContent(
            public val status: Status,
            public val field: ContentField,
        ) : NotGranted {
            override val kind: FailureKind get() = FailureKind.peerBroken

            override fun toString(): String = "$PATH/NotGranted/WithContent(${status.code}, $field)"
        }

        /** The proxy answered a request for an address with [status], and named no address it would receive at: it knows nothing of relays. */
        @Value
        public class WithoutAddress(
            public val status: Status,
        ) : NotGranted {
            override val kind: FailureKind get() = FailureKind.declined

            override fun toString(): String = "$PATH/NotGranted/WithoutAddress(${status.code})"
        }

        /** No answer came in time. */
        public data object AnswerTooLate : NotGranted {
            override val kind: FailureKind get() = FailureKind.tooSlow

            override fun toString(): String = "$PATH/NotGranted/AnswerTooLate"
        }
    }

    /** The connection ended first, as [end] says. */
    @Value
    public class ConnectionEnded(
        public val end: QuicConnectionEnd,
    ) : UdpTunnelNotOpened {
        override val kind: FailureKind get() = end.asEnd().kind

        override fun toString(): String = "$PATH/ConnectionEnded(${end.asEnd()})"
    }

    private companion object {
        const val PATH = "Failure/Http3/UdpTunnelNotOpened"
    }
}

private fun waitOf(hint: RetryHint): Wait =
    when (hint) {
        RetryHint.Unstated -> Wait.Unstated
        is RetryHint.After -> Wait.AtLeast(hint.delay)
    }

/** The fields that say a message has content, which a message that starts the capsule protocol must not have (RFC 9297 section 3.2). */
@ExperimentalHttpApi
public enum class ContentField(
    internal val field: String,
) {
    /** None of them: the status alone is wrong. */
    None(""),
    ContentLength("content-length"),
    ContentType("content-type"),
    TransferEncoding("transfer-encoding"),
    ;

    internal companion object {
        /** The first of them that [names] have. */
        fun of(names: Sequence<String>): ContentField =
            names.firstNotNullOfOrNull { name -> entries.firstOrNull { it != None && it.field == name } } ?: None
    }
}
