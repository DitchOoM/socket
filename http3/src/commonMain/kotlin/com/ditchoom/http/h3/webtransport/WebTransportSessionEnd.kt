@file:OptIn(InternalQuicApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.asHttp3End
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.UnfinishedWhy

// How a WebTransport session ends (draft-ietf-webtrans-http3-17 section 6): the end its app is told, and what that end asks of the wire.

/** What a session that ended is in the report of an owner whose end it did not wait for. */
internal sealed interface SessionLeftAs {
    /** Wound down, or told otherwise already: a side closed it, its block threw, or this side closed the connection under it. */
    data object InOrder : SessionLeftAs

    /** Cut short, for [why]. */
    class CutShort(
        val why: UnfinishedWhy,
    ) : SessionLeftAs
}

/**
 * A session's end, set once: the [end] everyone is answered, what this side still [owes] the CONNECT stream for it, and what it is [leftAs] in its
 * owner's report. An [End] alone does not say the last: this side resets a session that it closed the connection of, and one that it gave up.
 */
internal class SessionOver private constructor(
    val end: End,
    val owes: ConnectOwes,
    val leftAs: SessionLeftAs,
) {
    /** This end at the end of a graceful limit: the peer had not acknowledged all that was finished, and the rest was cut. */
    fun atLimit(): SessionOver = SessionOver(end, owes, SessionLeftAs.CutShort(UnfinishedWhy.LimitReached))

    override fun toString(): String = "SessionOver($end, $owes)"

    companion object {
        /** This side closed with [code] and [reason], which is cut to what a close can carry already. */
        fun weClosed(
            code: UInt,
            reason: String,
        ): SessionOver = SessionOver(End.WeClosed(RawCode(code.toLong())), ConnectOwes.Close(code, reason), SessionLeftAs.InOrder)

        /** This side closed with nothing to say: its block returned. */
        val WeClosedClean: SessionOver = weClosed(0u, "")

        /** The peer sent WT_CLOSE_SESSION, or finished the CONNECT stream with none, which means code 0 and no reason. */
        fun peerClosed(
            code: UInt,
            reason: String,
        ): SessionOver =
            SessionOver(End.PeerClosed(RawCode(code.toLong()), PeerReason.of(reason)), ConnectOwes.Finish, SessionLeftAs.InOrder)

        /** The peer reset the CONNECT stream, or stopped it, with [code]. */
        fun peerReset(code: QuicAppErrorCode): SessionOver =
            cutShort(End.PeerReset(code), ConnectOwes.Reset(WebTransportWire.WT_SESSION_GONE))

        /** This side gives the session up with the HTTP/3 [code] because it was cancelled: with its connection, or by the app's own block. */
        fun cancelled(code: Long): SessionOver =
            SessionOver(End.WeReset(QuicAppErrorCode(code)), ConnectOwes.Reset(code), SessionLeftAs.InOrder)

        /** A capsule of this side could not be written, for [why], so the session is given up with the HTTP/3 [code]. */
        fun notWritten(
            code: Long,
            why: Failure,
        ): SessionOver =
            SessionOver(
                End.WeReset(QuicAppErrorCode(code)),
                ConnectOwes.Reset(code),
                SessionLeftAs.CutShort(UnfinishedWhy.CloseFailed(why)),
            )

        /** The session's block threw [thrown]. */
        fun threw(thrown: Throwable): SessionOver =
            SessionOver(End.Threw(thrown), ConnectOwes.Reset(Http3ErrorCode.INTERNAL_ERROR), SessionLeftAs.InOrder)

        /** The peer broke [rule] on the CONNECT stream. */
        fun violated(rule: Http3Violation): SessionOver = cutShort(rule, ConnectOwes.Reset(rule.errorCode))

        /** The QUIC connection ended under the session, as [end] says. */
        fun connectionEnded(end: QuicConnectionEnd): SessionOver =
            when (val under = end.underSession()) {
                // A connection that its own side closed is told by that close.
                is End.ByUs -> SessionOver(under, ConnectOwes.Nothing, SessionLeftAs.InOrder)
                else -> cutShort(under, ConnectOwes.Nothing)
            }

        private fun cutShort(
            end: End,
            owes: ConnectOwes,
        ): SessionOver = SessionOver(end, owes, SessionLeftAs.CutShort(UnfinishedWhy.PeerGone(end)))
    }
}

/**
 * The connection's end as the end of what was open on it. A side that closed the connection in order did not close the session: only a
 * session's own close is told as one.
 */
internal fun QuicConnectionEnd.underSession(): End =
    when (val end = asHttp3End()) {
        is End.PeerClosed -> End.PeerReset(end.code)
        is End.WeClosed -> End.WeReset(end.code)
        else -> end
    }

/** What a session's end asks this side to put on the CONNECT stream (draft-17 section 6). */
internal sealed interface ConnectOwes {
    /** WT_CLOSE_SESSION with [code] and [reason], and the FIN. */
    class Close(
        val code: UInt,
        val reason: String,
    ) : ConnectOwes {
        override fun toString(): String = "Close($code, \"$reason\")"
    }

    /** The FIN: the peer closed. */
    data object Finish : ConnectOwes

    /** A reset of both directions with the HTTP/3 [code]. */
    class Reset(
        val code: Long,
    ) : ConnectOwes {
        override fun toString(): String = "Reset($code)"
    }

    /** Nothing: the connection is over. */
    data object Nothing : ConnectOwes
}

/**
 * The connection error this broken rule is, if it is one (RFC 9114 sections 7.1 and 7.2: a frame that is unexpected or malformed is a
 * connection error, not the stream's), or null when only the CONNECT stream is reset. The same split a request stream's frame errors make.
 */
internal fun Http3Violation.connectionError(): Http3Violation? =
    takeIf { it.errorCode == Http3ErrorCode.FRAME_UNEXPECTED || it.errorCode == Http3ErrorCode.FRAME_ERROR }

/** Where a session is in its life. */
internal sealed interface SessionState {
    /** Its CONNECT is not answered yet: nothing on its CONNECT stream is read. */
    data object Pending : SessionState

    /** Its CONNECT was refused: the session never was. */
    data object NotEstablished : SessionState

    /** Established and usable. */
    data object Open : SessionState

    /** Established and usable; somebody asked that it be wound down. */
    data object Draining : SessionState

    /** Over, as [over] says. */
    class Ended(
        val over: SessionOver,
    ) : SessionState {
        val end: End get() = over.end

        override fun toString(): String = "Ended($over)"
    }
}

/** Who asked a session to wind down. */
@ExperimentalHttpApi
public enum class DrainBy {
    /** This side sent WT_DRAIN_SESSION. */
    Local,

    /** The peer sent WT_DRAIN_SESSION. */
    PeerSession,

    /** The peer's GOAWAY: the whole connection is going away. */
    PeerConnection,
}

/** What the next read of a session's CONNECT stream came to. */
internal sealed interface ConnectRead {
    /** The peer sent WT_DRAIN_SESSION. */
    data object Drain : ConnectRead

    /** The session ended, as [over] says. */
    class Over(
        val over: SessionOver,
    ) : ConnectRead

    /** The peer broke [rule], which ends the session. */
    class Violated(
        val rule: Http3Violation,
    ) : ConnectRead
}
