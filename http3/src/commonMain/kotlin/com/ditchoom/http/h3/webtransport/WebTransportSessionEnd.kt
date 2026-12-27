package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.Framing
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3FrameContext
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.io.datagram.DatagramCloseReason
import com.ditchoom.outcome.Value
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.StreamWrite

// What a WebTransport session is and how it ends (draft-ietf-webtrans-http3-17 §6): every way is a value, none a string.

/** A session's application close: a 32-bit [code] and a [reason] of at most 1024 UTF-8 bytes. */
class WebTransportClose private constructor(
    val code: UInt,
    val reason: String,
    /** The UTF-8 length of [reason], which the capsule's Length counts. */
    val reasonBytes: ByteCount,
) {
    override fun equals(other: Any?): Boolean = other is WebTransportClose && other.code == code && other.reason == reason

    override fun hashCode(): Int = code.hashCode() * 31 + reason.hashCode()

    override fun toString(): String = "WebTransportClose($code, \"$reason\")"

    companion object {
        /** Code 0 and no reason: what a peer's FIN without a capsule means. */
        val Clean: WebTransportClose = WebTransportClose(0u, "", 0.bytes)

        /** A close of [code] and [reason], or why there is none: a reason over 1024 UTF-8 bytes does not construct. */
        fun of(
            code: UInt,
            reason: String = "",
        ): WebTransportCloseOf {
            val bytes = Utf8.Lenient.size(reason)
            return if (bytes > WebTransportWire.MAX_CLOSE_REASON_BYTES) {
                WebTransportCloseOf.ReasonTooLong(bytes.toLong().bytes)
            } else {
                WebTransportCloseOf.Made(WebTransportClose(code, reason, bytes.bytes))
            }
        }
    }
}

/** What [WebTransportClose.of] made. */
sealed interface WebTransportCloseOf {
    /** The close, [close]. */
    @Value
    class Made(
        val close: WebTransportClose,
    ) : WebTransportCloseOf

    /** The reason was [bytes] UTF-8 bytes, over the 1024 the draft allows. */
    @Value
    class ReasonTooLong(
        val bytes: ByteCount,
    ) : WebTransportCloseOf
}

/** How a WebTransport session ended. Set once: the first end wins and every later call answers it. */
sealed interface WebTransportSessionEnd : DatagramCloseReason {
    /** The peer sent WT_CLOSE_SESSION, or finished the CONNECT stream with none ([WebTransportClose.Clean]). */
    @Value
    class ByPeer(
        val close: WebTransportClose,
    ) : WebTransportSessionEnd

    /** This side closed: a close was asked, or the session's block returned ([WebTransportClose.Clean]). */
    @Value
    class ByLocal(
        val close: WebTransportClose,
    ) : WebTransportSessionEnd

    /** The peer reset the CONNECT stream, or stopped it, with [code]. */
    @Value
    class AbortedByPeer(
        val code: QuicAppErrorCode,
    ) : WebTransportSessionEnd

    /** This side reset the CONNECT stream, for [why]. */
    @Value
    class AbortedByLocal(
        val why: WebTransportAbort,
    ) : WebTransportSessionEnd

    /** The peer broke the session's rules; the CONNECT stream was reset with the code [violation] names. */
    @Value
    class PeerViolated(
        val violation: WebTransportViolation,
    ) : WebTransportSessionEnd

    /** The QUIC connection ended under the session, as [end] says. */
    @Value
    class ConnectionEnded(
        val end: QuicConnectionEnd,
    ) : WebTransportSessionEnd
}

/** Why this side reset a session's CONNECT stream. */
sealed interface WebTransportAbort {
    /** The session's block threw [thrown]. */
    @Value
    class HandlerFailed(
        val thrown: Throwable,
    ) : WebTransportAbort

    /** The session's coroutine was cancelled. */
    data object Cancelled : WebTransportAbort

    /** A control capsule was refused, unsent: another call was writing on the CONNECT stream, which has one sender. */
    data object ControlStreamBusy : WebTransportAbort

    /** A control capsule was refused, unsent: it needs [neededBytes], more than the [maxBytes] a stream takes for one value. */
    @Value
    class CapsuleTooLarge(
        val neededBytes: ByteCount,
        val maxBytes: ByteCount,
    ) : WebTransportAbort

    /** A control capsule's write passed its deadline after QUIC took [bytesTaken] bytes; QUIC reset the direction. */
    @Value
    class WriteDeadlinePassed(
        val bytesTaken: Long,
    ) : WebTransportAbort
}

/** A rule of the session's CONNECT stream the peer broke. */
sealed interface WebTransportViolation {
    /** A WT_CLOSE_SESSION whose value was [bytes] long, under the 4-byte code. */
    @Value
    class CloseTooShort(
        val bytes: ByteCount,
    ) : WebTransportViolation

    /** A WT_CLOSE_SESSION reason that is not UTF-8. */
    data object ReasonNotUtf8 : WebTransportViolation

    /** A WT_CLOSE_SESSION reason of [bytes] bytes, over 1024. */
    @Value
    class ReasonTooLong(
        val bytes: ByteCount,
    ) : WebTransportViolation

    /** A WT_DRAIN_SESSION capsule whose value was [bytes] long: it carries none (RFC 9297 §3.3 asks a capsule for exactly its fields). */
    @Value
    class DrainNotEmpty(
        val bytes: ByteCount,
    ) : WebTransportViolation

    /** A capsule of [type] that WebTransport over HTTP/3 prohibits (WT_MAX_STREAM_DATA and WT_STREAM_DATA_BLOCKED, draft-17 §5.4). */
    @Value
    class ProhibitedCapsule(
        val type: Long,
    ) : WebTransportViolation

    /** Stream data after WT_CLOSE_SESSION. */
    data object BytesAfterClose : WebTransportViolation

    /** The stream ended inside a capsule, [bytes] of it read. */
    @Value
    class CapsuleTruncated(
        val bytes: ByteCount,
    ) : WebTransportViolation

    /** An HTTP/3 frame of [wireType] that has no place on a CONNECT stream once the session is up. */
    @Value
    class FrameOnConnectStream(
        val wireType: Long,
    ) : WebTransportViolation

    /** The stream's HTTP/3 framing broke [violation]. */
    @Value
    class Framing(
        val violation: Http3Violation,
    ) : WebTransportViolation
}

/** Whether the peer sent nothing but what this side ignores, too much of it. */
internal fun WebTransportViolation.isOnlyIgnored(): Boolean =
    this is WebTransportViolation.Framing && violation is Http3Violation.Abuse.NothingButIgnored

/**
 * The connection error this violation is, if it is one (RFC 9114 §7.1, §7.2: a frame that is unexpected or malformed
 * is a connection error, not the stream's), or null when only the CONNECT stream is reset. The same split a request
 * stream's frame errors make.
 */
internal fun WebTransportViolation.connectionError(): Http3Violation? =
    when (this) {
        is WebTransportViolation.FrameOnConnectStream ->
            if (wireType == WebTransportWire.WT_BIDI_STREAM_SIGNAL) {
                Http3Violation.WebTransportH3.WebTransportStreamSignalOutOfPlace
            } else {
                Http3Violation.Placement.UnexpectedFrame(wireType, Http3FrameContext.WEBTRANSPORT_CONNECT_STREAM)
            }
        is WebTransportViolation.Framing ->
            violation.takeIf { it.errorCode == Http3ErrorCode.FRAME_UNEXPECTED || it.errorCode == Http3ErrorCode.FRAME_ERROR }
        is WebTransportViolation.CloseTooShort, WebTransportViolation.ReasonNotUtf8, is WebTransportViolation.ReasonTooLong,
        WebTransportViolation.BytesAfterClose, is WebTransportViolation.CapsuleTruncated,
        is WebTransportViolation.DrainNotEmpty, is WebTransportViolation.ProhibitedCapsule,
        -> null
    }

/** The HTTP/3 code the CONNECT stream is reset with for this violation. */
internal fun WebTransportViolation.resetCode(): Long =
    when (this) {
        is WebTransportViolation.FrameOnConnectStream -> Http3ErrorCode.FRAME_UNEXPECTED
        is WebTransportViolation.Framing -> violation.errorCode
        is WebTransportViolation.CloseTooShort, WebTransportViolation.ReasonNotUtf8, is WebTransportViolation.ReasonTooLong,
        WebTransportViolation.BytesAfterClose, is WebTransportViolation.CapsuleTruncated,
        is WebTransportViolation.DrainNotEmpty, is WebTransportViolation.ProhibitedCapsule,
        -> Http3ErrorCode.MESSAGE_ERROR
    }

/** Where a session is in its life. */
@PublishedApi
internal sealed interface SessionState {
    /** Its CONNECT is not answered yet: nothing on its CONNECT stream is read. */
    data object Pending : SessionState

    /** Its CONNECT was refused: the session never was. */
    data object NotEstablished : SessionState

    /** Established and usable. */
    data object Open : SessionState

    /** Established and usable; [by] asked first that it be wound down. */
    @Value
    class Draining internal constructor(
        val by: DrainBy,
    ) : SessionState

    /** Over, as [end] says. */
    @Value
    class Ended internal constructor(
        val end: WebTransportSessionEnd,
    ) : SessionState
}

/** Who asked a session to wind down. */
enum class DrainBy {
    /** This side sent WT_DRAIN_SESSION. */
    Local,

    /** The peer sent WT_DRAIN_SESSION. */
    PeerSession,

    /** The peer's GOAWAY: the whole connection is going away. */
    PeerConnection,
}

/** What asking to drain answered. */
sealed interface WebTransportDrainAsk {
    /** This call asked: WT_DRAIN_SESSION will be sent. */
    data object Asked : WebTransportDrainAsk

    /** An earlier call asked; nothing more is sent. */
    data object AlreadyAsked : WebTransportDrainAsk

    /** The session had ended, as [end] says. */
    @Value
    class Ended(
        val end: WebTransportSessionEnd,
    ) : WebTransportDrainAsk
}

/** What waiting for a drain came to. */
sealed interface WebTransportDrain {
    /** [by] asked to drain. */
    @Value
    class Asked(
        val by: DrainBy,
    ) : WebTransportDrain

    /** The session ended, as [end] says, with no drain asked. */
    @Value
    class Ended(
        val end: WebTransportSessionEnd,
    ) : WebTransportDrain
}

/** What closing a session answered. */
sealed interface WebTransportCloseOutcome {
    /** This call ended the session; QUIC took the WT_CLOSE_SESSION capsule and the CONNECT stream's FIN. */
    data object Closed : WebTransportCloseOutcome

    /** This call ended the session, but the capsule did not go out, as [why] says. */
    @Value
    class ClosedUnsent(
        val why: CloseUnsent,
    ) : WebTransportCloseOutcome

    /** The session had already ended, as [end] says; nothing was sent. */
    @Value
    class EndedFirst(
        val end: WebTransportSessionEnd,
    ) : WebTransportCloseOutcome
}

/** Why a close's capsule did not go out. */
sealed interface CloseUnsent {
    /** QUIC refused the write, as [refusal] says. */
    @Value
    class Refused(
        val refusal: StreamWrite.NotWritten,
    ) : CloseUnsent

    /** The session's coroutine was cancelled before the write. */
    data object Cancelled : CloseUnsent
}

/** What the next read of a session's CONNECT stream came to. */
internal sealed interface ConnectRead {
    /** The peer sent WT_DRAIN_SESSION. */
    data object Drain : ConnectRead

    /** The session ended, as [end] says. */
    data class Over(
        val end: WebTransportSessionEnd,
    ) : ConnectRead
}
