@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.client.Http3Settings
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.asEnd
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Headers
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Target
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.put
import kotlin.time.Duration

/**
 * What an HTTP/3 connection tells the observer of its config ([com.ditchoom.transport.TransportConfig.withObserver]), a
 * client's and a server's alike: who opened, answered, reset, stopped and closed each request and stream, with which code
 * and why; the settings and limits that stopped something; GOAWAY; what a connection waits for. A fact about a stream is
 * [at] that stream of the connection (`h3#4/s8`); the rest are [at] the connection. WebTransport's own facts are
 * [com.ditchoom.http.h3.webtransport.WebTransportObserved].
 *
 * Header values, query values and a peer's text never print unless the config's disclosure shows them; message bodies are
 * never in a fact.
 */
sealed interface Http3Observed : Observed

/** Which end of the connection a fact is about. */
enum class H3Role {
    /** The end that sent the request. */
    Client,

    /** The end that answers it. */
    Server,
}

/** The request [at] was started by [role]: the client sent it, or the server received it. */
@ConsistentCopyVisibility
data class RequestStarted internal constructor(
    override val at: Where.Stream,
    val role: H3Role,
    val target: Target,
    val headers: Headers,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("role", Shown(role.name))
        out.put("target", target)
        out.put("headers", headers)
    }
}

/** The request [at] was answered with [status], which the server sent and the client received. */
@ConsistentCopyVisibility
data class RequestAnswered internal constructor(
    override val at: Where.Stream,
    val role: H3Role,
    val status: Int,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("role", Shown(role.name))
        out.put("status", status)
    }
}

/** This end reset the stream [at] with [code] (RESET_STREAM, and STOP_SENDING for the direction it reads), because of [why]. */
@ConsistentCopyVisibility
data class StreamResetByUs internal constructor(
    override val at: Where.Stream,
    val code: Long,
    val why: ResetWhy,
) : Fact(),
    Http3Observed {
    override val level: Level get() = if (code == Http3ErrorCode.NO_ERROR) Level.Info else Level.Warning

    override fun write(out: FactWriter) {
        out.putCode("code", code)
        out.put("why", why)
    }
}

/** The peer reset the stream [at] with [code] (RESET_STREAM): what it had sent and not finished is lost. */
@ConsistentCopyVisibility
data class StreamResetByPeer internal constructor(
    override val at: Where.Stream,
    val code: Long,
) : Fact(),
    Http3Observed {
    override val level: Level get() = if (code == Http3ErrorCode.NO_ERROR) Level.Info else Level.Warning

    override fun write(out: FactWriter) = out.putCode("code", code)
}

/** This end asked the peer to stop sending on the stream [at] with [code] (STOP_SENDING), because of [why]. */
@ConsistentCopyVisibility
data class StreamStoppedByUs internal constructor(
    override val at: Where.Stream,
    val code: Long,
    val why: ResetWhy,
) : Fact(),
    Http3Observed {
    override val level: Level get() = if (code == Http3ErrorCode.NO_ERROR) Level.Info else Level.Warning

    override fun write(out: FactWriter) {
        out.putCode("code", code)
        out.put("why", why)
    }
}

/** The peer asked this end to stop sending on the stream [at] with [code] (STOP_SENDING); the write that met it failed. */
@ConsistentCopyVisibility
data class StreamStoppedByPeer internal constructor(
    override val at: Where.Stream,
    val code: Long,
) : Fact(),
    Http3Observed {
    override val level: Level get() = if (code == Http3ErrorCode.NO_ERROR) Level.Info else Level.Warning

    override fun write(out: FactWriter) = out.putCode("code", code)
}

/**
 * The peer sent GOAWAY: [role] received it, with [id]. A server's GOAWAY names the first request stream it will not
 * process, a client's a push id (RFC 9114 §5.2); a later GOAWAY only lowers it, and the lowest is what is told.
 */
@ConsistentCopyVisibility
data class GoAwayReceived internal constructor(
    override val at: Where.Link,
    val role: H3Role,
    val id: Long,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("role", Shown(role.name))
        out.put("id", id)
    }
}

/** The peer's SETTINGS arrived, as [settings] says; the limits and switches in them decide what [role] may send. */
@ConsistentCopyVisibility
data class SettingsReceived internal constructor(
    override val at: Where.Link,
    val role: H3Role,
    val settings: Http3Settings,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("role", Shown(role.name))
        out.put("qpackCapacity", settings.qpackMaxTableCapacity)
        out.put("qpackBlockedStreams", settings.qpackBlockedStreams)
        out.put("maxFieldSection", settings.maxFieldSectionSize?.bytes?.let { Shown(it.toString()) } ?: Shown("unlimited"))
        out.put("connectProtocol", Shown(settings.enableConnectProtocol.toString()))
        out.put("datagrams", Shown(settings.h3DatagramEnabled.toString()))
        out.put("webTransportSessions", settings.wtMaxSessions)
    }
}

/**
 * This end closed the connection with [violation]'s code, because the peer broke that rule. Told once, by the end that
 * closes; the peer's own close, if it was the one, is QUIC's end of the connection.
 */
@ConsistentCopyVisibility
data class ConnectionAborted internal constructor(
    override val at: Where.Link,
    val role: H3Role,
    val violation: Http3Violation,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Problem

    override fun write(out: FactWriter) {
        out.put("role", Shown(role.name))
        out.putCode("code", violation.errorCode)
        out.put("violation", violation)
    }
}

/** The request was not sent: it breaks a limit the peer announced, as [violation] says; no stream was opened for it. */
@ConsistentCopyVisibility
data class RequestNotSent internal constructor(
    override val at: Where.Link,
    val violation: Http3Violation,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.putCode("code", violation.errorCode)
        out.put("violation", violation)
    }
}

/** The direction of a stream this end opens. */
enum class StreamDirection {
    Bidirectional,
    Unidirectional,
}

/** Why a stream could not be opened. */
sealed interface StreamNotOpened {
    /** The peer's limit on streams stayed reached for as long as the connection's open policy waits: its stream ids are used up. */
    data object PeerLimitReached : StreamNotOpened

    /** The connection ended first, as [end] says. */
    data class ConnectionEnded(
        val end: QuicConnectionEnd,
    ) : StreamNotOpened
}

/** A [direction] stream could not be opened, for [why]. */
@ConsistentCopyVisibility
data class StreamOpenFailed internal constructor(
    override val at: Where.Link,
    val direction: StreamDirection,
    val why: StreamNotOpened,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("direction", Shown(direction.name))
        when (why) {
            StreamNotOpened.PeerLimitReached -> out.put("why", Shown("PeerLimitReached"))
            is StreamNotOpened.ConnectionEnded -> out.put("end", why.end.asEnd())
        }
    }
}

/** What a connection waits for when the wait is a real one. */
enum class WaitingFor {
    /** The peer's SETTINGS, which have not arrived. */
    PeerSettings,

    /** The handshake's confirmation, which a request that arrived as 0-RTT needs before it runs. */
    HandshakeConfirmation,

    /** The sessions this connection ended to finish putting their end on the wire, before a CONNECT may be sent again. */
    EarlierSessionsEnding,
}

/** [at] waits for [waitingFor], for at most [within]; a wait that is over at once is not told. */
@ConsistentCopyVisibility
data class Waiting internal constructor(
    override val at: Where,
    val waitingFor: WaitingFor,
    val within: Duration,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("waitingFor", Shown(waitingFor.name))
        out.put("within", within)
    }
}

/** A field section on the stream [at] cannot be decoded until the peer's encoder has sent insertions up to [requiredInsertCount]. */
@ConsistentCopyVisibility
data class HeadersBlocked internal constructor(
    override val at: Where.Stream,
    val requiredInsertCount: Long,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) = out.put("requiredInsertCount", requiredInsertCount)
}
