@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Unfinished
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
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
 * What an owner's end left undelivered. [Clean] is the usual case and one shared object. [Incomplete] lists each connection
 * with something missing, and counts the connections whose last bytes the system took where nobody can see whether they
 * arrived (TCP on JVM, Android and Node).
 */
sealed interface ShutdownReport {
    data object Clean : ShutdownReport

    /** At least one of [unfinished] or [unseen] is not empty. */
    @Value
    class Incomplete internal constructor(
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

/** Bytes counted at the end. A layer that cannot see a count says so; it never guesses. */
sealed interface Counted {
    @Value
    class Known(
        val bytes: ByteCount,
    ) : Counted

    data object NotVisible : Counted
}
