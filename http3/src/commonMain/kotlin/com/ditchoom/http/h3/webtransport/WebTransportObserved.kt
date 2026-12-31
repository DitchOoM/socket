@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.tell
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.Value
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.sansio.Described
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
import com.ditchoom.webtransport.SessionNotOpened
import com.ditchoom.webtransport.WebTransportProtocol
import kotlin.time.Duration

/**
 * What an HTTP/3 connection's WebTransport sessions tell the observer of its config, beside [com.ditchoom.http.h3.Http3Observed]:
 * who opened, refused, drained and ended each session, with which code and why, and which streams the session left behind
 * unread. A session is told [at] its CONNECT stream (`h3#4/s0`), the stream whose id names it. What a session's streams
 * carry never appears; a reason text of a peer's close prints only where the disclosure shows everything.
 */
@ExperimentalHttpApi
public sealed interface WebTransportObserved : Observed

/** The layer of an HTTP/3 connection's WebTransport facts: `config.observe(WebTransport.Info, logger)`. */
@ExperimentalHttpApi
public object WebTransport : Layer<WebTransportObserved>("WebTransport", { it is WebTransportObserved })

/** The session [at] is established: [role] opened it (the client sent the CONNECT, the server answered it 2xx) as [version], with [protocol] agreed. */
@ExperimentalHttpApi
@Value
public class SessionOpened internal constructor(
    override val at: Where.Stream,
    public val role: H3Role,
    public val version: WebTransportVersion,
    public val protocol: WebTransportProtocol,
) : Fact(),
    WebTransportObserved {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("role", Shown(role.name))
        out.put("version", Shown(version.name))
        when (protocol) {
            WebTransportProtocol.None -> Unit
            is WebTransportProtocol.Chosen -> out.put("protocol", Foreign(protocol.name))
        }
    }
}

/** The client sent no CONNECT, for [refusal]: a limit, a setting the server lacks, GOAWAY, or a connection that ended. */
@ExperimentalHttpApi
@Value
public class SessionNotSent internal constructor(
    override val at: Where.Link,
    public val refusal: SessionNotOpened,
) : Fact(),
    WebTransportObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter): Unit = out.put("refusal", refusal)
}

/** The client's CONNECT was sent, and no session came of it, for [failure]: [at] its stream, or the connection when it was sent more than once. */
@ExperimentalHttpApi
@Value
public class SessionRejected internal constructor(
    override val at: Where,
    public val failure: SessionNotOpened,
) : Fact(),
    WebTransportObserved {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter): Unit = out.put("failure", failure)
}

/** Why this end, a server, answered a CONNECT with no session. */
@ExperimentalHttpApi
public sealed interface WebTransportServerRefusal {
    /** The client's SETTINGS did not arrive within the read deadline. */
    public data object SettingsNotInTime : WebTransportServerRefusal

    /** The CONNECT asked for what the client's own SETTINGS or transport parameters do not support. */
    public data object ClientLacksSupport : WebTransportServerRefusal

    /** The connection already carried [limit] sessions. */
    @Value
    public class OverSessionLimit(
        public val limit: UInt,
    ) : WebTransportServerRefusal

    /** The application's handler answered [status], or none: 404 when it returned without answering, 500 when it threw. */
    @Value
    public class Answered(
        public val status: Int,
    ) : WebTransportServerRefusal
}

/** This end, a server, refused the CONNECT [at] its stream, for [why]. */
@ExperimentalHttpApi
@Value
public class SessionRefusedByUs internal constructor(
    override val at: Where.Stream,
    public val why: WebTransportServerRefusal,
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
@ExperimentalHttpApi
@Value
public class SessionDraining internal constructor(
    override val at: Where.Stream,
    public val by: DrainBy,
) : Fact(),
    WebTransportObserved {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter): Unit = out.put("by", Shown(by.name))
}

/**
 * The session [at] ended as [end] says. [streams] of its data streams were still open at that moment, [receiving] of
 * them with their receiving direction open: those keep what QUIC holds for them until read or swept
 * ([StreamsLeftUnread]). Told once, by the side that settled the end.
 */
@ExperimentalHttpApi
@Value
public class SessionEnded internal constructor(
    override val at: Where.Stream,
    public val end: End,
    public val streams: Int,
    public val receiving: Int,
) : Fact(),
    WebTransportObserved {
    override val level: Level
        get() =
            when (end) {
                is End.PeerClosed -> if (end.code.isClean()) Level.Info else Level.Warning
                is End.WeClosed -> if (end.code.isClean()) Level.Info else Level.Warning
                is End.Threw, is End.Violated -> Level.Problem
                End.PeerFinished, End.WeFinished, is End.PeerReset, is End.WeReset, is End.Lost, is End.Truncated, is End.Overrun ->
                    Level.Warning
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
@ExperimentalHttpApi
@Value
public class StreamsLeftUnread internal constructor(
    override val at: Where.Stream,
    public val streams: Int,
    public val ids: List<QuicStreamId>,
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
@ExperimentalHttpApi
@Value
public class StreamHeld internal constructor(
    override val at: Where.Stream,
    public val session: WebTransportSessionId,
    public val within: Duration,
) : Fact(),
    WebTransportObserved {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("session", Shown(session.connectStream.id.toString()))
        out.put("within", within)
    }
}

/** Tells what [make] builds about this session, [at] its CONNECT stream, as the connection's observer's disclosure decides; with no observer nothing is built. */
internal inline fun WebTransportSessionCore.tell(crossinline make: Disclosure.(Where.Stream) -> Fact) =
    table.link.watch.tell { link -> make(Where.Stream(link, id.id)) }

/** Code 0, what a close says that has nothing to say. */
private fun EndCode.isClean(): Boolean = this is RawCode && wire == 0L

// What a failure carries that the peer wrote, or that quotes it, is foreign text. One exhaustive read of the type, and one of each group.
private fun FactWriter.put(
    name: String,
    failure: SessionNotOpened,
) {
    when (failure) {
        is SessionNotOpened.NoConnection ->
            group(name, Shown("NoConnection")) {
                put("reason", Shown(failure.why::class.simpleName ?: "?"))
                val why = failure.why
                if (why is Described) why.describe(this)
            }
        is SessionNotOpened.Refused -> group(name, Shown("ConnectRejected")) { put("status", failure.status.code) }
        is SessionNotOpened.CannotWebTransport -> putCannot(name, failure)
        is SessionNotOpened.Ended -> group(name, Shown("Ended")) { put("end", failure.end) }
        is SessionNotOpened.BadSetup -> putBadSetup(name, failure)
        is SessionNotOpened.NotKnown -> putNotKnown(name, failure)
    }
}

private fun FactWriter.putCannot(
    name: String,
    failure: SessionNotOpened.CannotWebTransport,
) {
    when (failure) {
        is SessionNotOpened.CannotWebTransport.PeerDoesNotSupport ->
            group(name, Shown("PeerDoesNotSupport")) { put("missing", Shown(failure.missing.textOr("?"))) }
        is SessionNotOpened.CannotWebTransport.PeerSessionLimit ->
            group(
                name,
                Shown("PeerSessionLimit"),
            ) { put("attempts", failure.attempts) }
        is SessionNotOpened.CannotWebTransport.SessionLimitReached ->
            group(name, Shown("SessionLimitReached")) { put("open", failure.open.toLong()) }
        SessionNotOpened.CannotWebTransport.ConnectionGoingAway -> put(name, Shown("ConnectionGoingAway"))
        SessionNotOpened.CannotWebTransport.SettingsDeadlinePassed -> put(name, Shown("SettingsDeadlinePassed"))
        SessionNotOpened.CannotWebTransport.ConnectDeadlinePassed -> put(name, Shown("ConnectDeadlinePassed"))
        // A case a later version adds to the group is told by its class name.
        else -> put(name, Shown(failure::class.simpleName ?: "?"))
    }
}

private fun FactWriter.putBadSetup(
    name: String,
    failure: SessionNotOpened.BadSetup,
) {
    when (failure) {
        SessionNotOpened.BadSetup.NotEnabledLocally -> put(name, Shown("NotEnabledLocally"))
        SessionNotOpened.BadSetup.DialCheckNotPossible -> put(name, Shown("DialCheckNotPossible"))
        SessionNotOpened.BadSetup.PinsAfterTheHandshake -> put(name, Shown("PinsAfterTheHandshake"))
        is SessionNotOpened.BadSetup.ProtocolUnencodable -> group(name, Shown("ProtocolUnencodable")) { put("name", Foreign(failure.name)) }
        // A case a later version adds to the group is told by its class name.
        else -> put(name, Shown(failure::class.simpleName ?: "?"))
    }
}

private fun FactWriter.putNotKnown(
    name: String,
    failure: SessionNotOpened.NotKnown,
) {
    when (failure) {
        is SessionNotOpened.NotKnown.ProtocolMismatch ->
            group(
                name,
                Shown("ProtocolMismatch"),
            ) { put("answered", Foreign(failure.answered)) }
        is SessionNotOpened.NotKnown.MalformedConnectResponse ->
            group(name, Shown("MalformedConnectResponse")) { put("violation", Foreign(failure.violation.textOr("?"))) }
        is SessionNotOpened.NotKnown.PlatformFailed ->
            group(name, Shown("PlatformFailed")) { put("detail", Foreign(failure.detail.textOr("?"))) }
        is SessionNotOpened.NotKnown.Unnamed -> group(name, Shown("Unnamed")) { put("reason", Shown(failure.why::class.simpleName ?: "?")) }
        // A case a later version adds to the group is told by its class name.
        else -> put(name, Shown(failure::class.simpleName ?: "?"))
    }
}
