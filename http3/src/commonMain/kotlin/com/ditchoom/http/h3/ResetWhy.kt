@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h3.webtransport.WebTransportWire
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.group
import com.ditchoom.sansio.put
import com.ditchoom.webtransport.WebTransportStreamCode
import kotlin.time.Duration

/**
 * Why this side reset or stopped a stream: every place that does names one, so a fact about the reset says who decided
 * and for what. A closed set; the code that went on the wire is told beside it.
 */
@ExperimentalHttpApi
public sealed interface ResetWhy {
    /** The caller gave up on the request or session. */
    public data object Cancelled : ResetWhy

    /** The application reset or stopped a WebTransport stream, with a code of its own. */
    public data object ByApplication : ResetWhy

    /** The server answered with an error status while the request's content was going out: the content stops, the answer is read on. */
    public data object AnsweredEarly : ResetWhy

    /** The stream was closed with part of what the peer sent unread. It is also the reason when more was to be ignored than is allowed: the error code tells which. */
    public data object LeftUnread : ResetWhy

    /** The peer sent nothing within [deadline] of what it owed: a head, a message, a type prefix. */
    @Value
    public class PeerStalled(
        public val deadline: Duration,
    ) : ResetWhy

    /** The message on it broke a rule that is the stream's alone, as [violation] says. */
    @Value
    public class MessageMalformed(
        public val violation: Http3Violation,
    ) : ResetWhy

    /** The stream arrived after this side aborted the connection with [code]; it is answered with that code. */
    @Value
    public class AfterAbort(
        public val code: Long,
    ) : ResetWhy

    /** The request came on a stream this side's last GOAWAY named unprocessed: it is refused before any processing, to be sent again elsewhere. */
    public data object RejectedAfterGoAway : ResetWhy

    /** The peer ended or reset the stream inside its own header. */
    public data object HeaderIncomplete : ResetWhy

    /** The handler of a request threw. */
    public data object HandlerFailed : ResetWhy

    /** A WebTransport CONNECT came while the connection carries as many sessions as its limit. */
    public data object OverSessionLimit : ResetWhy

    /** A WebTransport CONNECT came and the client's SETTINGS were not in time. */
    public data object SettingsNotInTime : ResetWhy

    /** A WebTransport CONNECT asked for what the client's own SETTINGS or transport do not support. */
    public data object PeerLacksWebTransport : ResetWhy

    /** This end sent a CONNECT, and what came back left no session: the CONNECT stream is given up. */
    public data object ConnectNotEstablished : ResetWhy

    /** The server chose a protocol the client did not offer. */
    public data object ProtocolMismatch : ResetWhy

    /** A WebTransport stream arrived while as many wait for their session as the connection allows. */
    public data object HoldsFull : ResetWhy

    /** A WebTransport stream named a session that ended, or its session's end came to its limit before the peer had acknowledged it. */
    public data object SessionGone : ResetWhy

    /** A WebTransport stream named a session that was refused, or that did not appear in time. */
    public data object SessionNotEstablished : ResetWhy
}

internal fun FactWriter.put(
    name: String,
    why: ResetWhy,
) {
    when (why) {
        ResetWhy.Cancelled, ResetWhy.ByApplication, ResetWhy.LeftUnread, ResetWhy.HeaderIncomplete,
        ResetWhy.HandlerFailed, ResetWhy.OverSessionLimit, ResetWhy.SettingsNotInTime, ResetWhy.PeerLacksWebTransport,
        ResetWhy.ConnectNotEstablished, ResetWhy.ProtocolMismatch, ResetWhy.HoldsFull, ResetWhy.SessionGone,
        ResetWhy.SessionNotEstablished, ResetWhy.RejectedAfterGoAway, ResetWhy.AnsweredEarly,
        -> put(name, Shown(why::class.simpleName ?: "ResetWhy"))
        is ResetWhy.PeerStalled -> group(name, Shown("PeerStalled")) { put("deadline", why.deadline) }
        is ResetWhy.MessageMalformed -> group(name, Shown("MessageMalformed")) { put("violation", why.violation) }
        is ResetWhy.AfterAbort -> group(name, Shown("AfterAbort")) { putCode("code", why.code) }
    }
}

/** [code] as its HTTP/3 or WebTransport name and number, `H3_REQUEST_CANCELLED(0x10c)`; a code with no name is its number. */
internal fun FactWriter.putCode(
    name: String,
    code: Long,
) = put(name, Shown(codeText(code)))

internal fun codeText(code: Long): String {
    val label =
        when (code) {
            Http3ErrorCode.NO_ERROR -> "H3_NO_ERROR"
            Http3ErrorCode.GENERAL_PROTOCOL_ERROR -> "H3_GENERAL_PROTOCOL_ERROR"
            Http3ErrorCode.INTERNAL_ERROR -> "H3_INTERNAL_ERROR"
            Http3ErrorCode.STREAM_CREATION_ERROR -> "H3_STREAM_CREATION_ERROR"
            Http3ErrorCode.CLOSED_CRITICAL_STREAM -> "H3_CLOSED_CRITICAL_STREAM"
            Http3ErrorCode.FRAME_UNEXPECTED -> "H3_FRAME_UNEXPECTED"
            Http3ErrorCode.FRAME_ERROR -> "H3_FRAME_ERROR"
            Http3ErrorCode.EXCESSIVE_LOAD -> "H3_EXCESSIVE_LOAD"
            Http3ErrorCode.DATAGRAM_ERROR -> "H3_DATAGRAM_ERROR"
            Http3ErrorCode.ID_ERROR -> "H3_ID_ERROR"
            Http3ErrorCode.SETTINGS_ERROR -> "H3_SETTINGS_ERROR"
            Http3ErrorCode.MISSING_SETTINGS -> "H3_MISSING_SETTINGS"
            Http3ErrorCode.REQUEST_REJECTED -> "H3_REQUEST_REJECTED"
            Http3ErrorCode.REQUEST_CANCELLED -> "H3_REQUEST_CANCELLED"
            Http3ErrorCode.REQUEST_INCOMPLETE -> "H3_REQUEST_INCOMPLETE"
            Http3ErrorCode.MESSAGE_ERROR -> "H3_MESSAGE_ERROR"
            Http3ErrorCode.CONNECT_ERROR -> "H3_CONNECT_ERROR"
            Http3ErrorCode.VERSION_FALLBACK -> "H3_VERSION_FALLBACK"
            Http3ErrorCode.QPACK_DECOMPRESSION_FAILED -> "QPACK_DECOMPRESSION_FAILED"
            Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR -> "QPACK_ENCODER_STREAM_ERROR"
            Http3ErrorCode.QPACK_DECODER_STREAM_ERROR -> "QPACK_DECODER_STREAM_ERROR"
            WebTransportWire.WT_BUFFERED_STREAM_REJECTED -> "WT_BUFFERED_STREAM_REJECTED"
            WebTransportWire.WT_SESSION_GONE -> "WT_SESSION_GONE"
            WebTransportWire.WT_FLOW_CONTROL_ERROR -> "WT_FLOW_CONTROL_ERROR"
            WebTransportWire.WT_ALPN_ERROR -> "WT_ALPN_ERROR"
            WebTransportWire.WT_REQUIREMENTS_NOT_MET -> "WT_REQUIREMENTS_NOT_MET"
            else ->
                return when (val decoded = WebTransportWire.decodeStreamCode(code)) {
                    is WebTransportStreamCode.Application -> "WT_APPLICATION_ERROR(${decoded.code.value})"
                    is WebTransportStreamCode.SessionGone, is WebTransportStreamCode.BufferedStreamRejected,
                    is WebTransportStreamCode.Other,
                    -> "0x${code.toString(16)}"
                }
        }
    return "$label(0x${code.toString(16)})"
}
