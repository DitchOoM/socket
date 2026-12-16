@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.putCode
import com.ditchoom.http.h3.tell
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.asEnd
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Foreign
import com.ditchoom.sansio.Layer
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.group
import com.ditchoom.sansio.put
import kotlin.time.Duration

/**
 * What an HTTP/3 connection's WebTransport sessions tell the observer of its config, beside [com.ditchoom.http.h3.Http3Observed]:
 * who opened, refused, drained and ended each session, with which code and why, and which streams the session left behind
 * unread. A session is told [at] its CONNECT stream (`h3#4/s0`), the stream whose id names it. What a session's streams
 * carry never appears; a reason text of a peer's close prints only where the disclosure shows everything.
 */
sealed interface WebTransportObserved : Observed

/** The layer of an HTTP/3 connection's WebTransport facts: `config.observe(WebTransport.Info, logger)`. */
object WebTransport : Layer<WebTransportObserved>("WebTransport", { it is WebTransportObserved })

/** The session [at] is established: [role] opened it (the client sent the CONNECT, the server answered it 2xx) as [version], with [subprotocol] agreed. */
@ConsistentCopyVisibility
data class SessionOpened internal constructor(
    override val at: Where.Stream,
    val role: H3Role,
    val version: WebTransportVersion,
    val subprotocol: WebTransportSubprotocol,
) : Fact(),
    WebTransportObserved {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("role", Shown(role.name))
        out.put("version", Shown(version.name))
        when (subprotocol) {
            WebTransportSubprotocol.None -> Unit
            is WebTransportSubprotocol.Chosen -> out.put("subprotocol", Foreign(subprotocol.name))
        }
    }
}

/** The client sent no CONNECT, for [refusal]: a limit, a setting the server lacks, GOAWAY, or a connection that ended. */
@ConsistentCopyVisibility
data class SessionNotSent internal constructor(
    override val at: Where.Link,
    val refusal: WebTransportRefusal,
) : Fact(),
    WebTransportObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) = out.put("refusal", refusal)
}

/** The client's CONNECT was sent, and no session came of it, for [failure]: [at] its stream, or the connection when it was sent more than once. */
@ConsistentCopyVisibility
data class SessionRejected internal constructor(
    override val at: Where,
    val failure: WebTransportConnectFailure,
) : Fact(),
    WebTransportObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) = out.put("failure", failure)
}

/** Why this end, a server, answered a CONNECT with no session. */
sealed interface WebTransportServerRefusal {
    /** The client's SETTINGS did not arrive within the read deadline. */
    data object SettingsNotInTime : WebTransportServerRefusal

    /** The CONNECT asked for what the client's own SETTINGS or transport parameters do not support. */
    data object ClientLacksSupport : WebTransportServerRefusal

    /** The connection already carried [limit] sessions. */
    data class OverSessionLimit(
        val limit: UInt,
    ) : WebTransportServerRefusal

    /** The application's handler answered [status], or none: 404 when it returned without answering, 500 when it threw. */
    data class Answered(
        val status: Int,
    ) : WebTransportServerRefusal
}

/** This end, a server, refused the CONNECT [at] its stream, for [why]. */
@ConsistentCopyVisibility
data class SessionRefusedByUs internal constructor(
    override val at: Where.Stream,
    val why: WebTransportServerRefusal,
) : Fact(),
    WebTransportObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        when (why) {
            WebTransportServerRefusal.SettingsNotInTime -> out.put("why", Shown("SettingsNotInTime"))
            WebTransportServerRefusal.ClientLacksSupport -> out.put("why", Shown("ClientLacksSupport"))
            is WebTransportServerRefusal.OverSessionLimit ->
                out.group(
                    "why",
                    Shown("OverSessionLimit"),
                ) { put("limit", why.limit.toLong()) }
            is WebTransportServerRefusal.Answered -> out.group("why", Shown("Answered")) { put("status", why.status) }
        }
    }
}

/** [by] asked the session [at] to wind down: it goes on until its streams are done or it is closed. Told once, for the first ask. */
@ConsistentCopyVisibility
data class SessionDraining internal constructor(
    override val at: Where.Stream,
    val by: DrainBy,
) : Fact(),
    WebTransportObserved {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) = out.put("by", Shown(by.name))
}

/**
 * The session [at] ended as [end] says. [streams] of its data streams were still open at that moment, [receiving] of
 * them with their receiving direction open: those keep what QUIC holds for them until read or swept
 * ([StreamsLeftUnread]). Told once, by the side that settled the end.
 */
@ConsistentCopyVisibility
data class SessionEnded internal constructor(
    override val at: Where.Stream,
    val end: WebTransportSessionEnd,
    val streams: Int,
    val receiving: Int,
) : Fact(),
    WebTransportObserved {
    override val level: Level
        get() =
            when (end) {
                is WebTransportSessionEnd.ByLocal -> if (end.close == WebTransportClose.Clean) Level.Info else Level.Warning
                is WebTransportSessionEnd.ByPeer -> if (end.close == WebTransportClose.Clean) Level.Info else Level.Warning
                is WebTransportSessionEnd.AbortedByPeer, is WebTransportSessionEnd.ConnectionEnded -> Level.Warning
                is WebTransportSessionEnd.AbortedByLocal ->
                    if (end.why is WebTransportAbort.HandlerFailed) Level.Problem else Level.Warning
                is WebTransportSessionEnd.PeerViolated -> Level.Problem
            }

    override fun write(out: FactWriter) {
        out.put("end", end)
        out.put("streams", streams)
        out.put("receiving", receiving)
    }
}

/**
 * The app left the ended session [at] while [streams] of its streams (by id, [ids]) had their receiving direction open: what QUIC
 * held for them, bytes nobody read, was dropped, and each was stopped with `WT_SESSION_GONE`. Not told when there were none.
 */
@ConsistentCopyVisibility
data class StreamsLeftUnread internal constructor(
    override val at: Where.Stream,
    val streams: Int,
    val ids: List<QuicStreamId>,
) : Fact(),
    WebTransportObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("streams", streams)
        out.put(
            "ids",
            Shown(
                ids.take(MAX_IDS).joinToString(", ") { it.id.toString() } + if (ids.size > MAX_IDS) ", +${ids.size - MAX_IDS} more" else "",
            ),
        )
    }

    private companion object {
        const val MAX_IDS = 8
    }
}

/** The stream [at], named for session [session] that is not known yet, waits up to [within] for it: its CONNECT may still be coming. */
@ConsistentCopyVisibility
data class StreamHeld internal constructor(
    override val at: Where.Stream,
    val session: WebTransportSessionId,
    val within: Duration,
) : Fact(),
    WebTransportObserved {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("session", Shown(session.connectStream.id.toString()))
        out.put("within", within)
    }
}

/** Tells what [make] builds about this session, [at] its CONNECT stream, as the connection's observer's disclosure decides; with no observer nothing is built. */
internal inline fun WebTransportSessionCore.tell(make: Disclosure.(Where.Stream) -> Fact) =
    table.link.watch.tell { link -> make(Where.Stream(link, id.id)) }

private fun FactWriter.put(
    name: String,
    refusal: WebTransportRefusal,
) {
    when (refusal) {
        WebTransportRefusal.NotEnabledLocally -> put(name, Shown("NotEnabledLocally"))
        is WebTransportRefusal.PeerLacks ->
            group(name, Shown("PeerLacks")) { put("missing", Shown(refusal.missing.joinToString(", ") { it.name })) }
        is WebTransportRefusal.SessionLimit -> group(name, Shown("SessionLimit")) { put("open", refusal.open.toLong()) }
        WebTransportRefusal.ConnectionGoingAway -> put(name, Shown("ConnectionGoingAway"))
        WebTransportRefusal.SettingsDeadlinePassed -> put(name, Shown("SettingsDeadlinePassed"))
        is WebTransportRefusal.SubprotocolUnencodable -> group(name, Shown("SubprotocolUnencodable")) { put("name", Foreign(refusal.name)) }
        is WebTransportRefusal.ConnectionEnded -> group(name, Shown("ConnectionEnded")) { put("end", refusal.end.asEnd()) }
    }
}

private fun FactWriter.put(
    name: String,
    failure: WebTransportConnectFailure,
) {
    when (failure) {
        is WebTransportConnectFailure.Rejected -> group(name, Shown("Rejected")) { put("status", failure.status) }
        is WebTransportConnectFailure.SubprotocolMismatch ->
            group(name, Shown("SubprotocolMismatch")) {
                put("answered", Foreign(failure.answered))
            }
        is WebTransportConnectFailure.StreamReset -> group(name, Shown("StreamReset")) { putCode("code", failure.code) }
        is WebTransportConnectFailure.PeerSessionLimit -> group(name, Shown("PeerSessionLimit")) { put("attempts", failure.attempts) }
        is WebTransportConnectFailure.MalformedResponse -> group(name, Shown("MalformedResponse")) { put("violation", failure.violation) }
        WebTransportConnectFailure.DeadlinePassed -> put(name, Shown("DeadlinePassed"))
        is WebTransportConnectFailure.ConnectionEnded -> group(name, Shown("ConnectionEnded")) { put("end", failure.end.asEnd()) }
    }
}

private fun FactWriter.put(
    name: String,
    close: WebTransportClose,
) {
    group(name, Shown("Close")) {
        put("code", close.code.toLong())
        if (close.reasonBytes.inWholeBytes > 0) put("reason", Foreign(close.reason))
    }
}

internal fun FactWriter.put(
    name: String,
    end: WebTransportSessionEnd,
) {
    when (end) {
        is WebTransportSessionEnd.ByPeer -> group(name, Shown("ByPeer")) { put("close", end.close) }
        is WebTransportSessionEnd.ByLocal -> group(name, Shown("ByLocal")) { put("close", end.close) }
        is WebTransportSessionEnd.AbortedByPeer -> group(name, Shown("AbortedByPeer")) { putCode("code", end.code.value) }
        is WebTransportSessionEnd.AbortedByLocal -> group(name, Shown("AbortedByLocal")) { put("why", end.why) }
        is WebTransportSessionEnd.PeerViolated -> group(name, Shown("PeerViolated")) { put("violation", end.violation) }
        is WebTransportSessionEnd.ConnectionEnded -> group(name, Shown("ConnectionEnded")) { put("end", end.end.asEnd()) }
    }
}

private fun FactWriter.put(
    name: String,
    why: WebTransportAbort,
) {
    when (why) {
        is WebTransportAbort.HandlerFailed -> group(name, Shown("HandlerFailed")) { put("thrown", why.thrown) }
        WebTransportAbort.Cancelled -> put(name, Shown("Cancelled"))
        WebTransportAbort.ControlStreamBusy -> put(name, Shown("ControlStreamBusy"))
        is WebTransportAbort.CapsuleTooLarge ->
            group(name, Shown("CapsuleTooLarge")) {
                put("needed", why.neededBytes)
                put("max", why.maxBytes)
            }
        is WebTransportAbort.WriteDeadlinePassed -> group(name, Shown("WriteDeadlinePassed")) { put("taken", why.bytesTaken) }
    }
}

private fun FactWriter.put(
    name: String,
    violation: WebTransportViolation,
) {
    when (violation) {
        is WebTransportViolation.CloseTooShort -> group(name, Shown("CloseTooShort")) { put("bytes", violation.bytes) }
        WebTransportViolation.ReasonNotUtf8 -> put(name, Shown("ReasonNotUtf8"))
        is WebTransportViolation.ReasonTooLong -> group(name, Shown("ReasonTooLong")) { put("bytes", violation.bytes) }
        is WebTransportViolation.DrainNotEmpty -> group(name, Shown("DrainNotEmpty")) { put("bytes", violation.bytes) }
        is WebTransportViolation.ProhibitedCapsule -> group(name, Shown("ProhibitedCapsule")) { put("type", violation.type) }
        WebTransportViolation.BytesAfterClose -> put(name, Shown("BytesAfterClose"))
        is WebTransportViolation.CapsuleTruncated -> group(name, Shown("CapsuleTruncated")) { put("bytes", violation.bytes) }
        is WebTransportViolation.FrameOnConnectStream -> group(name, Shown("FrameOnConnectStream")) { put("wireType", violation.wireType) }
        is WebTransportViolation.Framing -> group(name, Shown("Framing")) { put("violation", violation.violation) }
    }
}
