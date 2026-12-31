@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.outcome.End
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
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
 * What an HTTP/2 client connection tells the observer of its config ([com.ditchoom.transport.TransportConfig.observe] with
 * [Http2]): the settings each side announced, each stream opened, answered, reset and ended and how, GOAWAY both ways, the windows
 * that stop a stream from sending and for how long, pings, the rule the peer broke, and a close that was asked. A fact about a stream
 * is [at] that stream of the connection (`h2#4/s3`), the rest [at] the connection. No header value, no content byte and no query
 * value is ever in a fact unless the config's disclosure shows it.
 */
@ExperimentalHttpApi
public sealed interface Http2Observed : Observed

/** The layer of an HTTP/2 connection's facts: `config.observe(Http2.Warning, logger)`. */
@ExperimentalHttpApi
public object Http2 : Layer<Http2Observed>("Http2", { it is Http2Observed })

/** Which end of the connection a fact is about. */
@ExperimentalHttpApi
public enum class H2Side {
    /** This end. */
    Us,

    /** The peer. */
    Peer,
}

/** A SETTINGS identifier (RFC 9113 §6.5.2). */
@ExperimentalHttpApi
@JvmInline
public value class H2SettingId internal constructor(
    internal val wire: Int,
) {
    /** Its name, or `UNKNOWN_n`. */
    public val name: String
        get() =
            when (wire) {
                1 -> "HEADER_TABLE_SIZE"
                2 -> "ENABLE_PUSH"
                3 -> "MAX_CONCURRENT_STREAMS"
                4 -> "INITIAL_WINDOW_SIZE"
                5 -> "MAX_FRAME_SIZE"
                6 -> "MAX_HEADER_LIST_SIZE"
                else -> "UNKNOWN_$wire"
            }

    override fun toString(): String = name
}

/** One setting of a SETTINGS frame: [id] and [value]. */
@ExperimentalHttpApi
public class H2Setting internal constructor(
    public val id: H2SettingId,
    public val value: Long,
) {
    override fun equals(other: Any?): Boolean = other is H2Setting && other.id == id && other.value == value

    override fun hashCode(): Int = 31 * id.hashCode() + value.hashCode()

    override fun toString(): String = "$id=$value"
}

/** [side] sent a SETTINGS frame with [settings] (in the frame's order). The peer's are the limits this end then obeys. */
@ExperimentalHttpApi
public class H2SettingsSent internal constructor(
    override val at: Where.Link,
    public val side: H2Side,
    public val settings: List<H2Setting>,
) : Fact(),
    Http2Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("side", Shown(side.name))
        out.put("settings", Shown(settings.joinToString(", ")))
    }
}

/** [side] acknowledged the SETTINGS the other end sent. */
@ExperimentalHttpApi
public class H2SettingsAcked internal constructor(
    override val at: Where.Link,
    public val side: H2Side,
) : Fact(),
    Http2Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter): Unit = out.put("side", Shown(side.name))
}

/** This end opened the request stream [at]: [target] says the method and the path. */
@ExperimentalHttpApi
public class H2StreamOpened internal constructor(
    override val at: Where.Stream,
    public val target: Target,
) : Fact(),
    Http2Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter): Unit = out.put("target", target)
}

/** The stream [at] was answered with [status]. */
@ExperimentalHttpApi
public class H2StreamAnswered internal constructor(
    override val at: Where.Stream,
    public val status: Int,
) : Fact(),
    Http2Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter): Unit = out.put("status", status)
}

/**
 * The stream [at] ended as [end] says, after [received] bytes of its response content. A [Level.Info] when the response was whole;
 * otherwise a [Level.Warning]: the peer or we reset it (the code is in [end]), a GOAWAY refused it, or the connection ended under it.
 */
@ExperimentalHttpApi
public class H2StreamEnded internal constructor(
    override val at: Where.Stream,
    public val end: End,
    public val received: ByteCount,
) : Fact(),
    Http2Observed {
    override val level: Level get() = if (end === End.PeerFinished) Level.Info else Level.Warning

    override fun write(out: FactWriter) {
        out.put("end", end)
        out.put("received", received)
    }
}

/** [by] reset the stream [at] with [code] (RST_STREAM): what was not delivered is lost. A [Level.Info] for NO_ERROR, else a [Level.Warning]. */
@ExperimentalHttpApi
public class H2StreamReset internal constructor(
    override val at: Where.Stream,
    public val by: H2Side,
    public val code: H2Code,
    /** Why the stream was reset: the broken rule when this end reset it for one (an [H2Violation]), else the peer's reset or our own choice. */
    public val end: End,
) : Fact(),
    Http2Observed {
    override val level: Level get() = if (code === H2Code.NoError) Level.Info else Level.Warning

    override fun write(out: FactWriter) {
        out.put("by", Shown(by.name))
        out.put("code", Shown(code.toString()))
        out.put("end", end)
    }
}

/** The peer sent GOAWAY: it processed no stream above [lastStream], with [code]; [refused] of our streams in flight were cut by it. */
@ExperimentalHttpApi
public class H2GoAwayReceived internal constructor(
    override val at: Where.Link,
    public val lastStream: Long,
    public val code: H2Code,
    public val refused: Int,
) : Fact(),
    Http2Observed {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("lastStream", lastStream)
        out.put("code", Shown(code.toString()))
        out.put("refused", refused)
    }
}

/** This end sent GOAWAY with [code]: a close in order is NO_ERROR (a [Level.Info]); anything else is why it gave the connection up. */
@ExperimentalHttpApi
public class H2GoAwaySent internal constructor(
    override val at: Where.Link,
    public val code: H2Code,
) : Fact(),
    Http2Observed {
    override val level: Level get() = if (code === H2Code.NoError) Level.Info else Level.Warning

    override fun write(out: FactWriter): Unit = out.put("code", Shown(code.toString()))
}

/** What a send window belongs to. */
@ExperimentalHttpApi
public enum class H2Window {
    /** The stream's own window: its peer has not granted more. */
    Stream,

    /** The whole connection's window: every stream shares it. */
    Connection,
}

/** The stream [at] has content to send and none of the [window] to send it in: it waits for the peer's WINDOW_UPDATE. */
@ExperimentalHttpApi
public class H2WindowStalled internal constructor(
    override val at: Where.Stream,
    public val window: H2Window,
) : Fact(),
    Http2Observed {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter): Unit = out.put("window", Shown(window.name))
}

/** The stream [at], stalled on its [window], may send again after [stalledFor]. */
@ExperimentalHttpApi
public class H2WindowOpened internal constructor(
    override val at: Where.Stream,
    public val window: H2Window,
    public val stalledFor: Duration,
) : Fact(),
    Http2Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("window", Shown(window.name))
        out.put("stalledFor", stalledFor)
    }
}

/** This end sent a PING; the peer's ACK is [H2PingAcked], and a connection whose ACK never comes ends as lost. */
@ExperimentalHttpApi
public class H2PingSent internal constructor(
    override val at: Where.Link,
) : Fact(),
    Http2Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter): Unit = Unit
}

/** The peer answered our PING after [took]. */
@ExperimentalHttpApi
public class H2PingAcked internal constructor(
    override val at: Where.Link,
    public val took: Duration,
) : Fact(),
    Http2Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter): Unit = out.put("took", took)
}

/** The peer sent a PING, which this end answers. A [Level.Debug] fact. */
@ExperimentalHttpApi
public class H2PingReceived internal constructor(
    override val at: Where.Link,
) : Fact(),
    Http2Observed {
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter): Unit = Unit
}

/** The connection [at] was given up because of [refusal]: a rule the peer broke, or a bound that passed: this end sends GOAWAY with its code. A [Level.Problem]. */
@ExperimentalHttpApi
public class H2Refused internal constructor(
    override val at: Where.Link,
    public val refusal: End.Broke,
) : Fact(),
    Http2Observed {
    override val level: Level get() = Level.Problem

    override fun write(out: FactWriter): Unit = out.put("refusal", refusal)
}

/**
 * [by] asked the connection [at] to close; it waits for [waits] before it is over: [CloseWaits.StreamsInFlight] while streams are open,
 * [CloseWaits.Nothing] when none is. A close in order sends GOAWAY once the streams have ended.
 */
@ExperimentalHttpApi
public class H2CloseAsked internal constructor(
    override val at: Where.Link,
    public val by: CloseAsker,
    public val waits: CloseWaits,
    public val streamsInFlight: Int,
) : Fact(),
    Http2Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("by", Shown(by.name))
        out.put("waits", Shown(waits.name))
        out.put("streamsInFlight", streamsInFlight)
    }
}

/** Which bound of [H2AbuseLimits] (or of the connection's own memory) an [H2Flooded] is about. */
@ExperimentalHttpApi
public enum class H2Flood {
    /** Peer RST_STREAMs of streams with a handler (CVE-2023-44487). */
    RapidReset,

    /** RST_STREAMs this side sent for the peer's malformed requests and frames (CVE-2025-8671). */
    MadeYouReset,

    /** CONTINUATION frames, or bytes, or time of one header block (CVE-2024-27316), or the time of one frame that is not whole. */
    Continuation,

    /** PING frames the connection owes answers to (CVE-2019-9512); reading stops until they are written. */
    Ping,

    /** SETTINGS frames the connection owes ACKs to (CVE-2019-9515); reading stops until they are written. */
    Settings,

    /** RST_STREAMs owed for frames on closed streams (CVE-2019-9514). */
    ResetsOwed,

    /** Empty frames (CVE-2019-9518). */
    EmptyFrames,

    /** PRIORITY frames (CVE-2019-9513). */
    Priority,

    /** A response waiting for a window it will never get (CVE-2019-9511). */
    WindowStall,

    /** Milliseconds in which the peer took no byte of what was written to it, against the wait it had. */
    SendStall,

    /** A header section over the list size the connection advertised: answered 431, decoded and dropped. */
    HeaderList,
}

/**
 * A bound of [row] was reached on the connection [at]: [count] events (or octets) against [limit]. A trip that ends the connection is
 * followed by [H2Refused]; a trip that only holds reading back, or answers one stream, is not. A [Level.Warning].
 */
@ExperimentalHttpApi
public class H2Flooded internal constructor(
    override val at: Where.Link,
    public val row: H2Flood,
    public val count: Long,
    public val limit: Long,
) : Fact(),
    Http2Observed {
    override val level: Level get() = Level.Warning

    override fun write(out: FactWriter) {
        out.put("row", Shown(row.name))
        out.put("count", count)
        out.put("limit", limit)
    }
}
