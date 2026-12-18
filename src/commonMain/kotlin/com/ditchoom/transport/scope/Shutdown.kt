@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Rejected
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Where
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How an owner ends. */
sealed interface Shutdown {
    /**
     * Stop accepting, refuse opens, let handlers finish, send what was written, wait for acks, say goodbye, close; what is
     * left at [within] ends as with [Immediate].
     */
    data class Graceful(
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
class ScopeEnded(
    val by: ScopeEnd,
) : Rejected {
    override fun toString(): String = "Failure/Rejected/ScopeEnded($by)"
}

/**
 * What an owner's end left undelivered. [Clean] is the usual case and one shared object. [Incomplete] lists each connection
 * with something missing, and counts the connections whose last bytes the system took where nobody can see whether they
 * arrived (TCP on JVM, Android and Node).
 */
sealed interface ShutdownReport {
    data object Clean : ShutdownReport

    /** At least one of [unfinished] or [unseen] is not empty. */
    @ConsistentCopyVisibility
    data class Incomplete internal constructor(
        val unfinished: List<Unfinished>,
        val unseen: Int,
    ) : ShutdownReport {
        override fun toString(): String = "Incomplete(unfinished=${unfinished.size}, unseen=$unseen)"
    }
}

/**
 * The report of one connection, server or link that ended on its own (`QuicConnection.close(how)`): [ShutdownReport.Clean]
 * when it left nothing, else [ShutdownReport.Incomplete] with [unfinished] and [unseen]. The owner builds its own.
 */
@InternalSocketApi
fun shutdownReportOf(
    unfinished: List<Unfinished>,
    unseen: Int = 0,
): ShutdownReport = if (unfinished.isEmpty() && unseen == 0) ShutdownReport.Clean else ShutdownReport.Incomplete(unfinished, unseen)

/**
 * One connection, server or link that ended with something missing. Each protocol has its own type, in its own module and
 * worded in its own delivery type (`TcpDelivery`, `QuicStreamDelivery`), so a TCP ack never makes an MQTT message acked.
 */
interface Unfinished {
    val at: Where.Link
    val why: UnfinishedWhy
}

/** Why something was left. */
sealed interface UnfinishedWhy {
    /** The graceful limit passed first. */
    data object LimitReached : UnfinishedWhy

    /** An immediate shutdown overtook a graceful one. */
    data object Overtaken : UnfinishedWhy

    /** Asked to end immediately. */
    data object Immediate : UnfinishedWhy

    /** A throw cut it ([OnThrow.Cut]). */
    data object Cut : UnfinishedWhy

    /** The peer or the network ended it first, as [end] says. */
    data class PeerGone(
        val end: End,
    ) : UnfinishedWhy

    /** The close itself failed, as [failure] says; the rest still closed. */
    data class CloseFailed(
        val failure: Failure,
    ) : UnfinishedWhy
}

/** Bytes counted at the end. A layer that cannot see a count says so; it never guesses. */
sealed interface Counted {
    data class Known(
        val bytes: ByteCount,
    ) : Counted

    data object NotVisible : Counted
}
