@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h1

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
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
import kotlin.time.Duration

/**
 * What an HTTP/1.1 client connection tells the observer of its config ([com.ditchoom.transport.TransportConfig.observe] with
 * [Http1]): the request sent, the response head, how the exchange ended and whether the connection is kept for the next one or
 * why not, a connection lent from the pool (new, or reused after how long idle) and retired, the rule the peer broke, and a close
 * that was asked. Every fact is [at] the connection (`h1#4`). No header value, no content byte and no query value is in a fact
 * unless the config's disclosure shows it.
 */
@ExperimentalHttpApi
public sealed interface Http1Observed : Observed

/** The layer of an HTTP/1.1 connection's facts: `config.observe(Http1.Warning, logger)`. */
@ExperimentalHttpApi
public object Http1 : Layer<Http1Observed>("Http1", { it is Http1Observed })

/** How a response's content is framed (RFC 9112 §6.3). */
@ExperimentalHttpApi
public enum class H1Framing {
    /** No content: HEAD, 1xx, 204, 304, or a length of nothing. */
    None,

    /** A declared length: a cut is seen as a cut. */
    Length,

    /** Chunks ending in a last chunk: a cut is seen as a cut. */
    Chunked,

    /** Whatever arrives until the server closes: a cut looks the same as the end. */
    UntilClose,

    /** The connection switched protocols. */
    Switched,
}

/** What a response asked of the connection after it. */
@ExperimentalHttpApi
public enum class H1Persistence {
    /** It may carry another exchange. */
    KeepAlive,

    /** The response said it closes after this one. */
    Close,
}

/** Why a connection is not used for another exchange. */
@ExperimentalHttpApi
public enum class H1CloseReason {
    /** The response said `Connection: close` (or is HTTP/1.0 without keep-alive). */
    ResponseAsked,

    /** The request asked it (`Connection: close`, HTTP/1.0), or the app closed the connection while the exchange ran. */
    RequestAsked,

    /** The request was not all sent when the response ended: what is left of it would be read as the next request. */
    RequestUnfinished,

    /** The content ran until the server closed. */
    UntilClose,

    /** The connection failed. */
    Failed,

    /** The link ended. */
    LinkEnded,

    /** The connection switched to another protocol. */
    Switched,
}

/** What becomes of the connection once an exchange ended. */
@ExperimentalHttpApi
public sealed interface H1Then {
    /** It stays open for the next exchange. */
    public object Reusable : H1Then {
        override fun toString(): String = "Reusable"
    }

    /** It closes, for [reason]. */
    public class Closing(
        public val reason: H1CloseReason,
    ) : H1Then {
        override fun equals(other: Any?): Boolean = other is Closing && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "Closing($reason)"
    }
}

/** How an exchange ended, as far as the connection can tell. */
@ExperimentalHttpApi
public sealed interface H1Outcome {
    /** The response was whole: its declared length or its last chunk arrived. */
    public object Whole : H1Outcome {
        override fun toString(): String = "Whole"
    }

    /**
     * The server closed and that ended the content, which had no length: whole or cut cannot be told from here, and a body cut
     * by a dying server looks the same.
     */
    public object WholeByClose : H1Outcome {
        override fun toString(): String = "WholeByClose"
    }

    /** The connection switched protocols (101, or 2xx to CONNECT) and the exchange is over. */
    public object Switched : H1Outcome {
        override fun toString(): String = "Switched"
    }

    /** The exchange did not complete: [end] says how (a truncation tells the bytes expected and got). */
    public class Cut(
        public val end: End,
    ) : H1Outcome {
        override fun equals(other: Any?): Boolean = other is Cut && other.end == end

        override fun hashCode(): Int = end.hashCode()

        override fun toString(): String = "Cut($end)"
    }
}

/** A request began: [target] shows the method and the path, and the query values only as the disclosure allows. */
@ExperimentalHttpApi
public class H1RequestSent internal constructor(
    override val at: Where.Link,
    public val target: Target,
) : Fact(),
    Http1Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter): Unit = out.put("target", target)
}

/** The final response head: [status], how its content is [framing] and what it asks of the connection. */
@ExperimentalHttpApi
public class H1Responded internal constructor(
    override val at: Where.Link,
    public val status: Int,
    public val framing: H1Framing,
    public val persistence: H1Persistence,
) : Fact(),
    Http1Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("status", status)
        out.put("framing", Shown(framing.name))
        out.put("persistence", Shown(persistence.name))
    }
}

/** An interim (1xx) response head arrived. A [Level.Debug] fact. */
@ExperimentalHttpApi
public class H1Interim internal constructor(
    override val at: Where.Link,
    public val status: Int,
) : Fact(),
    Http1Observed {
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter): Unit = out.put("status", status)
}

/**
 * The exchange ended as [outcome] says after [read] bytes of the response were read, and the connection [then] stays or goes.
 * A [Level.Info] when the response was whole; a [Level.Warning] when it was cut, or whole only because the server closed.
 */
@ExperimentalHttpApi
public class H1ExchangeEnded internal constructor(
    override val at: Where.Link,
    public val outcome: H1Outcome,
    public val read: ByteCount,
    public val then: H1Then,
) : Fact(),
    Http1Observed {
    override val level: Level
        get() =
            when (outcome) {
                H1Outcome.Whole, H1Outcome.Switched -> Level.Info
                H1Outcome.WholeByClose, is H1Outcome.Cut -> Level.Warning
            }

    override fun write(out: FactWriter) {
        out.put("outcome", Shown(outcome.toString()))
        out.put("read", read)
        out.put("then", Shown(then.toString()))
    }
}

/** The peer broke a rule, or a bound passed: the connection is given up. A [Level.Problem]. */
@ExperimentalHttpApi
public class H1Refused internal constructor(
    override val at: Where.Link,
    public val refusal: End.Broke,
) : Fact(),
    Http1Observed {
    override val level: Level get() = Level.Problem

    override fun write(out: FactWriter): Unit = out.put("refusal", refusal)
}

/** [by] asked the connection to close; it waits for [waits]: [CloseWaits.ExchangeInFlight] while an exchange is, else nothing. */
@ExperimentalHttpApi
public class H1CloseAsked internal constructor(
    override val at: Where.Link,
    public val by: CloseAsker,
    public val waits: CloseWaits,
) : Fact(),
    Http1Observed {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) {
        out.put("by", Shown(by.name))
        out.put("waits", Shown(waits.name))
    }
}

/** Whether a lent connection is new or carried an exchange before. */
@ExperimentalHttpApi
public sealed interface H1Reuse {
    /** Dialled for this exchange. */
    public object Dialled : H1Reuse {
        override fun toString(): String = "Dialled"
    }

    /** Carried an exchange before, and sat idle [idleFor] since. */
    public class Reused(
        public val idleFor: Duration,
    ) : H1Reuse {
        override fun toString(): String = "Reused(idleFor=$idleFor)"
    }
}

/**
 * The pool lent this connection for an exchange: new, or reused after it sat idle. A reused connection the server closed meanwhile
 * fails the exchange, and the retry is a new one.
 */
@ExperimentalHttpApi
public class H1Lent
    @InternalHttpApi
    constructor(
        override val at: Where.Link,
        public val reuse: H1Reuse,
    ) : Fact(),
        Http1Observed {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) {
            out.put("reuse", Shown(reuse.toString()))
        }
    }

/** Why the pool retired a connection. */
@ExperimentalHttpApi
public enum class H1RetiredWhy {
    /** It was idle past its keep time, or older than the pool's lifetime, when it was due to be lent. */
    TooOldToLend,

    /** Its idle time ran out. */
    IdleTooLong,

    /** The exchange's response asked it closed, or it did not end whole. */
    NotReusable,

    /** It could not be kept: the pool is closed, or the server's keep-alive time is spent, or its lifetime is. */
    NoRoomToKeep,

    /** The caller left the exchange before its end. */
    BorrowerLeft,

    /** The link ended. */
    LinkEnded,

    /** A VPN came up beside the network it is on, which it may not go around: it finished what it carried, and the next call dials. */
    BesideVpn,
}

/** The pool retired the connection, for [why]. */
@ExperimentalHttpApi
public class H1Retired
    @InternalHttpApi
    constructor(
        override val at: Where.Link,
        public val why: H1RetiredWhy,
    ) : Fact(),
        Http1Observed {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter): Unit = out.put("why", Shown(why.name))
    }
