@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h3.client.FieldSectionLimit
import com.ditchoom.http.h3.client.Http3Settings
import com.ditchoom.outcome.Value
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.asEnd
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Headers
import com.ditchoom.sansio.Layer
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Target
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.put
import kotlin.jvm.JvmInline
import kotlin.time.Duration

/**
 * What an HTTP/3 connection tells the observer of its config ([com.ditchoom.transport.TransportConfig.observe] with [Http3]), a
 * client's and a server's alike: who opened, answered, reset, stopped and closed each request and stream, with which code
 * and why; the settings and limits that stopped something; GOAWAY; what a connection waits for. A fact about a stream is
 * [at] that stream of the connection (`h3#4/s8`); the rest are [at] the connection. WebTransport's own facts are
 * [com.ditchoom.http.h3.webtransport.WebTransportObserved].
 *
 * Header values, query values and a peer's text never print unless the config's disclosure shows them; message bodies are
 * never in a fact.
 */
@ExperimentalHttpApi
public sealed interface Http3Observed : Observed

/** The layer of an HTTP/3 connection's facts: `config.observe(Http3.Warning, logger)`; add `Quic.Warning` for the layer below. */
@ExperimentalHttpApi
public object Http3 : Layer<Http3Observed>("Http3", { it is Http3Observed })

/**
 * This HTTP/3 connection [at] runs on the QUIC connection [on], whose own facts are told [at] that name: told once, as the
 * HTTP/3 connection begins. A QUIC connection nobody named (its config had no observer) is not joined: no fact is told.
 */
@ExperimentalHttpApi
@Value
public class Joined internal constructor(
    override val at: Where.Link,
    public val on: Where.Link,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter): Unit = out.put("on", Shown(on.toString()))
}

/** Which end of the connection a fact is about. */
@ExperimentalHttpApi
public enum class H3Role {
    /** The end that sent the request. */
    Client,

    /** The end that answers it. */
    Server,
}

/** The request [at] was started by [role]: the client sent it, or the server received it. */
@ExperimentalHttpApi
@Value
public class RequestStarted internal constructor(
    override val at: Where.Stream,
    public val role: H3Role,
    public val target: Target,
    public val headers: Headers,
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
@ExperimentalHttpApi
@Value
public class RequestAnswered internal constructor(
    override val at: Where.Stream,
    public val role: H3Role,
    public val status: Int,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("role", Shown(role.name))
        out.put("status", status)
    }
}

/** This end reset the stream [at] with [code] (RESET_STREAM, and STOP_SENDING for the direction it reads), because of [why]. */
@ExperimentalHttpApi
@Value
public class StreamResetByUs internal constructor(
    override val at: Where.Stream,
    public val code: QuicAppErrorCode,
    public val why: ResetWhy,
) : Fact(),
    Http3Observed {
    override val level: Level get() = if (code.value == Http3ErrorCode.NO_ERROR) Level.Info else Level.Warning

    override fun write(out: FactWriter) {
        out.putCode("code", code.value)
        out.put("why", why)
    }
}

/** The peer reset the stream [at] with [code] (RESET_STREAM): what it had sent and not finished is lost. */
@ExperimentalHttpApi
@Value
public class StreamResetByPeer internal constructor(
    override val at: Where.Stream,
    public val code: QuicAppErrorCode,
) : Fact(),
    Http3Observed {
    override val level: Level get() = if (code.value == Http3ErrorCode.NO_ERROR) Level.Info else Level.Warning

    override fun write(out: FactWriter): Unit = out.putCode("code", code.value)
}

/** This end asked the peer to stop sending on the stream [at] with [code] (STOP_SENDING), because of [why]. */
@ExperimentalHttpApi
@Value
public class StreamStoppedByUs internal constructor(
    override val at: Where.Stream,
    public val code: QuicAppErrorCode,
    public val why: ResetWhy,
) : Fact(),
    Http3Observed {
    override val level: Level get() = if (code.value == Http3ErrorCode.NO_ERROR) Level.Info else Level.Warning

    override fun write(out: FactWriter) {
        out.putCode("code", code.value)
        out.put("why", why)
    }
}

/** The peer asked this end to stop sending on the stream [at] with [code] (STOP_SENDING); the write that met it failed. */
@ExperimentalHttpApi
@Value
public class StreamStoppedByPeer internal constructor(
    override val at: Where.Stream,
    public val code: QuicAppErrorCode,
) : Fact(),
    Http3Observed {
    override val level: Level get() = if (code.value == Http3ErrorCode.NO_ERROR) Level.Info else Level.Warning

    override fun write(out: FactWriter): Unit = out.putCode("code", code.value)
}

/**
 * The peer sent GOAWAY: [role] received it, with [id]. A server's GOAWAY names the first request stream it will not
 * process, a client's a push id (RFC 9114 §5.2); a later GOAWAY only lowers it, and the lowest is what is told.
 */
@ExperimentalHttpApi
@Value
public class GoAwayReceived internal constructor(
    override val at: Where.Link,
    public val role: H3Role,
    public val id: GoAwayId,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("role", Shown(role.name))
        out.put("id", id.value)
    }
}

/** The peer's SETTINGS arrived, as [settings] says; the limits and switches in them decide what [role] may send. */
@ExperimentalHttpApi
@Value
public class SettingsReceived internal constructor(
    override val at: Where.Link,
    public val role: H3Role,
    public val settings: Http3Settings,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("role", Shown(role.name))
        out.put("qpackCapacity", settings.qpackMaxTableCapacity)
        out.put("qpackBlockedStreams", settings.qpackBlockedStreams)
        out.put(
            "maxFieldSection",
            when (val most = settings.maxFieldSectionSize) {
                is FieldSectionLimit.AtMost -> Shown(most.size.toString())
                FieldSectionLimit.Unlimited -> Shown("unlimited")
            },
        )
        out.put("connectProtocol", Shown(settings.enableConnectProtocol.toString()))
        out.put("datagrams", Shown(settings.h3Datagram.toString()))
        out.put("webTransportSessions", settings.wtMaxSessions)
    }
}

/**
 * This end closed the connection with [violation]'s code, because the peer broke that rule. Told once, by the end that
 * closes; the peer's own close, if it was the one, is QUIC's end of the connection.
 */
@ExperimentalHttpApi
@Value
public class ConnectionAborted internal constructor(
    override val at: Where.Link,
    public val role: H3Role,
    public val violation: Http3Violation,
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
@ExperimentalHttpApi
@Value
public class RequestNotSent internal constructor(
    override val at: Where.Link,
    public val violation: Http3Violation,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.putCode("code", violation.errorCode)
        out.put("violation", violation)
    }
}

/** The direction of a stream this end opens. */
@ExperimentalHttpApi
public enum class StreamDirection {
    Bidirectional,
    Unidirectional,
}

/** Why a stream could not be opened. */
@ExperimentalHttpApi
public sealed interface StreamNotOpened {
    /**
     * The open's deadline passed before the stream could be opened. All that is known is that the wait ended; the peer's limit
     * on streams may be why, and nothing here says it was.
     */
    public data object OpenDeadlinePassed : StreamNotOpened

    /** The connection ended first, as [end] says. */
    @Value
    public class ConnectionEnded(
        public val end: QuicConnectionEnd,
    ) : StreamNotOpened
}

/** A [direction] stream could not be opened, for [why]. */
@ExperimentalHttpApi
@Value
public class StreamOpenFailed internal constructor(
    override val at: Where.Link,
    public val direction: StreamDirection,
    public val why: StreamNotOpened,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("direction", Shown(direction.name))
        when (why) {
            StreamNotOpened.OpenDeadlinePassed -> out.put("why", Shown("OpenDeadlinePassed"))
            is StreamNotOpened.ConnectionEnded -> out.put("end", why.end.asEnd())
        }
    }
}

/** What a connection waits for when the wait is a real one. */
@ExperimentalHttpApi
public enum class WaitingFor {
    /** The peer's SETTINGS, which have not arrived. */
    PeerSettings,

    /** The handshake's confirmation, which a request that arrived as 0-RTT needs before it runs. */
    HandshakeConfirmation,

    /** The sessions this connection ended to finish putting their end on the wire, before a CONNECT may be sent again. */
    EarlierSessionsEnding,
}

/** [at] waits for [waitingFor], for at most [within]; a wait that is over at once is not told. */
@ExperimentalHttpApi
@Value
public class Waiting internal constructor(
    override val at: Where,
    public val waitingFor: WaitingFor,
    public val within: Duration,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("waitingFor", Shown(waitingFor.name))
        out.put("within", within)
    }
}

/** A field section on the stream [at] cannot be decoded until the peer's encoder has sent insertions up to [requiredInsertCount]. */
@ExperimentalHttpApi
@Value
public class HeadersBlocked internal constructor(
    override val at: Where.Stream,
    public val requiredInsertCount: Long,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter): Unit = out.put("requiredInsertCount", requiredInsertCount)
}

/**
 * The peer has neither acknowledged nor cancelled [sections] field sections [role] sent that reference the QPACK dynamic table (RFC 9204
 * §2.1.1), as many as this end remembers: until it lets some go, headers are sent with the static table alone, which costs bytes and is no
 * error. Told once a connection, when that first happens.
 */
@ExperimentalHttpApi
@Value
public class FieldSectionsUnanswered internal constructor(
    override val at: Where.Link,
    public val role: H3Role,
    public val sections: Int,
) : Fact(),
    Http3Observed {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("role", Shown(role.name))
        out.put("sections", sections)
    }
}

/**
 * What a GOAWAY names (RFC 9114 §5.2): the first request stream a server will not process, or a push id a client will not
 * accept. A varint, kept apart from the other numbers a fact carries.
 */
@ExperimentalHttpApi
@JvmInline
public value class GoAwayId(
    public val value: Long,
) {
    override fun toString(): String = value.toString()
}
