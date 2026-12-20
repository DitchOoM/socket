@file:OptIn(ExperimentalSansIoApi::class, InternalQuicApi::class)

package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.put

// What a QUIC connection tells of its streams: what quiche gave it, what it handed the app, what it wrote, and every way a
// stream ended or was cut. A stream's bytes are never in a fact. Facts about a stream are [Where.Stream] of the connection.

/** Which end acted. */
enum class Doer { Us, Peer }

/** The direction of a stream: both ways, or one. */
enum class QuicStreamDirection { Bidirectional, Unidirectional }

/** The stream [at] was opened, by [by]. A [Level.Debug] fact. */
@ConsistentCopyVisibility
data class StreamOpened
    @InternalQuicApi
    constructor(
        override val at: Where.Stream,
        val by: Doer,
        val direction: QuicStreamDirection,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Debug

        override fun write(out: FactWriter) {
            out.put("by", Shown(by.name))
            out.put("direction", Shown(direction.name))
        }
    }

/**
 * quiche gave the connection [bytes] of the stream [at], and [end] says whether the peer's FIN came with them: the data is the
 * connection's from here, whether a reader takes it or it is dropped ([StreamDiscarded]). A [Level.Debug] fact.
 */
@ConsistentCopyVisibility
data class StreamReceived
    @InternalQuicApi
    constructor(
        override val at: Where.Stream,
        val bytes: ByteCount,
        val end: StreamEnd,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Debug

        override fun write(out: FactWriter) {
            out.put("bytes", bytes)
            out.put("fin", Shown((end == StreamEnd.Fin).toString()))
        }
    }

/** [bytes] of the stream [at] were handed to the app, with the peer's FIN when [end] is [StreamEnd.Fin]. A [Level.Debug] fact. */
@ConsistentCopyVisibility
data class StreamDelivered
    @InternalQuicApi
    constructor(
        override val at: Where.Stream,
        val bytes: ByteCount,
        val end: StreamEnd,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Debug

        override fun write(out: FactWriter) {
            out.put("bytes", bytes)
            out.put("fin", Shown((end == StreamEnd.Fin).toString()))
        }
    }

/**
 * A read of the stream [at] gave back the [had] bytes it was shown, because it needs [needed] in one piece, and asks again.
 * A read that does so many times without [had] growing is not making progress. A [Level.Debug] fact.
 */
@ConsistentCopyVisibility
data class StreamReadGivenBack
    @InternalQuicApi
    constructor(
        override val at: Where.Stream,
        val had: ByteCount,
        val needed: ByteCount,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Debug

        override fun write(out: FactWriter) {
            out.put("had", had)
            out.put("needed", needed)
        }
    }

/** The app offered [offered] to the stream [at]; quiche took [taken], and our FIN went with it when [end] is [StreamEnd.Fin]. A [Level.Debug] fact. */
@ConsistentCopyVisibility
data class StreamWritten
    @InternalQuicApi
    constructor(
        override val at: Where.Stream,
        val offered: ByteCount,
        val taken: ByteCount,
        val end: StreamEnd,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Debug

        override fun write(out: FactWriter) {
            out.put("offered", offered)
            out.put("taken", taken)
            out.put("fin", Shown((end == StreamEnd.Fin).toString()))
        }
    }

/** Whether a stream's FIN rode with the bytes of a fact. */
enum class StreamEnd {
    /** The stream goes on: no FIN with these bytes. */
    More,

    /** The FIN came with these bytes. */
    Fin,
}

/** The application error code a [StreamAborted] carries, or that quiche no longer says. */
sealed interface AbortCode {
    /** The code the RESET_STREAM or STOP_SENDING carried. */
    @Value
    class Reported(
        val code: QuicAppErrorCode,
    ) : AbortCode {
        override fun toString(): String = "Reported($code)"
    }

    /** No code: a peer's STOP_SENDING seen from a refused write. */
    data object Unreported : AbortCode
}

/** How a stream was cut: a RESET_STREAM ended a sending side, a STOP_SENDING asked the peer to stop. */
enum class AbortKind { Reset, Stop }

/** Why this end reset or stopped a stream. */
enum class AbortWhy(
    val level: Level,
) {
    /** The app asked: `reset` or `stop` on the stream. */
    AppAsked(Level.Info),

    /** The app's receiver threw, so the stream was given up. */
    ReceiverThrew(Level.Warning),

    /** A write that ends the stream stopped after quiche took part of it, so the peer would have read the part as the whole. */
    WriteCut(Level.Warning),

    /** The peer asked (its STOP_SENDING or RESET_STREAM): this is what it did to us. */
    PeerAsked(Level.Info),
}

/** The stream [at] was cut: [by] sent a [kind] with [code], because of [why]. */
@ConsistentCopyVisibility
data class StreamAborted
    @InternalQuicApi
    constructor(
        override val at: Where.Stream,
        val kind: AbortKind,
        val by: Doer,
        /** The application error code, or [AbortCode.Unreported] when quiche no longer says (a peer's STOP_SENDING seen from a refused write). */
        val code: AbortCode,
        val why: AbortWhy,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = why.level

        override fun write(out: FactWriter) {
            out.put("kind", Shown(kind.name))
            out.put("by", Shown(by.name))
            when (code) {
                is AbortCode.Reported -> out.put("code", code.code.value)
                AbortCode.Unreported -> Unit
            }
            out.put("why", Shown(why.name))
        }
    }

/** Why a stop that was asked for was not sent. */
enum class StopSkippedWhy {
    /** The stream had already given its end (the peer's FIN, or a reset) to a read: a stop would replace it with ours. */
    EndAlreadyGiven,

    /** Our receiving side of the stream was over already. */
    NotReceiving,
}

/** A stop asked for the stream [at] was not sent, because [why]. */
@ConsistentCopyVisibility
data class StopSkipped
    @InternalQuicApi
    constructor(
        override val at: Where.Stream,
        val why: StopSkippedWhy,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) = out.put("why", Shown(why.name))
    }

/** Why data the connection holds for a stream went to no reader. */
enum class DiscardWhy {
    /** Nobody reads the stream: what arrived is read and dropped so the peer gets its credit back. */
    NobodyReads,

    /** The app stopped reading the stream. */
    ReadingStopped,

    /** The app closed the stream without reading it to the end. */
    Abandoned,
}

/**
 * Data of the stream [at] was read from quiche and dropped, [bytes] of it, with the peer's FIN when [end] is [StreamEnd.Fin]: a reader that
 * comes later finds it gone. The peer will not send it again.
 */
@ConsistentCopyVisibility
data class StreamDiscarded
    @InternalQuicApi
    constructor(
        override val at: Where.Stream,
        val bytes: ByteCount,
        val end: StreamEnd,
        val why: DiscardWhy,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) {
            out.put("bytes", bytes)
            out.put("fin", Shown((end == StreamEnd.Fin).toString()))
            out.put("why", Shown(why.name))
        }
    }

/** An open of a [direction] stream waits: the peer's limit of them is spent. */
@ConsistentCopyVisibility
data class StreamOpenWaiting
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val direction: QuicStreamDirection,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) = out.put("direction", Shown(direction.name))
    }

/** How an open that waited for the peer's limit came out. */
enum class OpenWaitEnd(
    val level: Level,
) {
    /** The peer raised its limit and the stream was opened. */
    Granted(Level.Info),

    /** The connection's close point came first: the open was refused. */
    RefusedAtClose(Level.Warning),

    /** The connection ended first. */
    ConnectionEnded(Level.Warning),

    /** The caller gave up waiting (its deadline, or its cancellation). */
    Withdrawn(Level.Warning),
}

/** An open of a [direction] stream that waited for the peer's limit came out [how]. */
@ConsistentCopyVisibility
data class StreamOpenWaitEnd
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val direction: QuicStreamDirection,
        val how: OpenWaitEnd,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = how.level

        override fun write(out: FactWriter) {
            out.put("direction", Shown(direction.name))
            out.put("how", Shown(how.name))
        }
    }
