@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Unfinished
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How an owner ends. */
sealed interface Shutdown {
    /**
     * Stop accepting, refuse opens, let handlers finish, send what was written, wait for acks, say goodbye, close; what is
     * left at [within] ends as with [Immediate]; with [Duration.INFINITE] nothing is cut, however long it takes.
     */
    @Value
    class Graceful(
        val within: Duration = DEFAULT_WITHIN,
    ) : Shutdown {
        override fun toString(): String = "Graceful($within)"
    }

    /** Wait for nobody: drop our queues, one goodbye, close. A message cut in half resets its stream or connection. */
    data object Immediate : Shutdown

    companion object {
        /** QUIC's close limit today. */
        val DEFAULT_WITHIN: Duration = 10.seconds
    }
}

/** What a throw out of a stream's block or handler cuts. [OnThrow] values work everywhere; [CutConnection] only for streams. */
sealed interface StreamOnThrow {
    /** The stream's whole connection is cut, as if the connection's own block threw. */
    data object CutConnection : StreamOnThrow

    /** The default for a stream: what the connection's own [OnThrow] says. */
    data object Inherit : StreamOnThrow
}

/** What a throw out of a block or handler cuts: the smallest thing whose code threw. */
sealed interface OnThrow : StreamOnThrow {
    /** The default: the peer sees an error (reset, error code, no clean goodbye) for this thing only. */
    data object Cut : OnThrow

    /** End as if the block had returned. A message cut half way is still cut. */
    data object Finish : OnThrow
}

/** An open on an owner that is ending or ended: nothing was dialled, and nothing will be on this owner. */
@Value
@OptIn(ProtocolAuthor::class)
class ScopeEnded(
    val by: ScopeEnd,
) : NotOpened.OwnerEnded,
    NotBound.OwnerEnded {
    override val kind: FailureKind get() = FailureKind.stopped

    override fun toString(): String = "Failure/ScopeEnded($by)"
}

/**
 * What an end left undelivered, in three answers. [Clean] says nothing is known to be missing, and then [Clean.Confirmed] says
 * the end SAW that everything arrived, [Clean.HandedOver] that everything was sent and for some connections arrival cannot be seen
 * from here. [Incomplete] says something IS missing.
 *
 * Every producer decides once whether it may say [Clean.Confirmed], and writes the fact it rests on in its own KDoc; when in
 * doubt it answers [Clean.HandedOver]. A transport never says [Clean.Confirmed] for bytes it only gave to the system.
 */
sealed interface ShutdownReport {
    /** Nothing is known to be missing. Match `is ShutdownReport.Clean` for "nothing missing" and the leaf for how sure. */
    sealed interface Clean : ShutdownReport {
        /**
         * Everything arrived at the peer's system and this end saw it (its kernel acknowledged the bytes; that is not the peer's application having read them): TCP with a readable acknowledgement counter, QUIC's acknowledgements, an HTTP
         * connection or client whose every request got its answer, a datagram channel that sent nothing.
         */
        data object Confirmed : Clean

        /**
         * Everything was sent and nothing is known to be missing, but for [connections] of them the arrival cannot be seen here
         * (TCP on JVM, Android and Node; an Apple or Linux close that cannot read the counter; a datagram handed to the system;
         * a browser session). Always at least 1.
         */
        @Value
        class HandedOver internal constructor(
            val connections: Int,
        ) : Clean {
            override fun toString(): String = "HandedOver($connections)"
        }
    }

    /**
     * Something IS missing: [unfinished] is never empty (only [shutdownReportOf] makes one, and only from a non-empty list).
     * [unseen] counts, beside the entries, the connections whose last bytes the system took and whose arrival nobody can see.
     */
    @Value
    class Incomplete internal constructor(
        val unfinished: List<Unfinished>,
        val unseen: Int,
    ) : ShutdownReport {
        override fun toString(): String = "Incomplete(unfinished=${unfinished.size}, unseen=$unseen)"
    }
}

/**
 * The one place a report is made, for one connection, server or link that ended on its own (`QuicConnection.close(how)`), and for
 * an owner from what its connections answered: [ShutdownReport.Incomplete] when [unfinished] is not empty, else
 * [ShutdownReport.Clean.HandedOver] when [unseen] connections could not say, else [ShutdownReport.Clean.Confirmed]. So the
 * producer that passes `unseen = 0` is the one that says it saw everything arrive.
 */
@EngineApi
fun shutdownReportOf(
    unfinished: List<Unfinished>,
    unseen: Int = 0,
): ShutdownReport =
    when {
        unfinished.isNotEmpty() -> ShutdownReport.Incomplete(unfinished, unseen)
        unseen > 0 -> ShutdownReport.Clean.HandedOver(unseen)
        else -> ShutdownReport.Clean.Confirmed
    }

/** One [unfinished] and [unseen] as [shutdownReportOf] reads them. */
@EngineApi
fun shutdownReportOf(
    unfinished: Unfinished,
    unseen: Int = 0,
): ShutdownReport = ShutdownReport.Incomplete(listOf(unfinished), unseen)

/**
 * The end of [connections] whose last bytes went to the system where nobody sees them arrive: [ShutdownReport.Clean.HandedOver] of them (of one, by
 * default); [ShutdownReport.Clean.Confirmed] for none. Neither this nor [shutdownReportOf] can make an `Incomplete` without an entry, or a
 * `HandedOver` of nobody: the constructors are not public.
 */
@EngineApi
fun handedOver(connections: Int = 1): ShutdownReport =
    if (connections > 0) ShutdownReport.Clean.HandedOver(connections) else ShutdownReport.Clean.Confirmed

/** What this report lists as missing: empty for every [ShutdownReport.Clean]. */
@InternalSocketApi
val ShutdownReport.unfinishedList: List<Unfinished>
    get() = if (this is ShutdownReport.Incomplete) unfinished else emptyList()

/** How many connections could not say whether their last bytes arrived. */
@InternalSocketApi
val ShutdownReport.unseenCount: Int
    get() =
        when (this) {
            ShutdownReport.Clean.Confirmed -> 0
            is ShutdownReport.Clean.HandedOver -> connections
            is ShutdownReport.Incomplete -> unseen
        }

/** Bytes counted at the end. A layer that cannot see a count says so; it never guesses. */
sealed interface Counted {
    @Value
    class Known(
        val bytes: ByteCount,
    ) : Counted

    data object NotVisible : Counted
}
