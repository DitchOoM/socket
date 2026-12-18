@file:Suppress("unused", "UNUSED_PARAMETER")
@file:OptIn(ExperimentalContracts::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

// Design sketch for the alpha09 connection owner (~/git/socket-design-drafts/connection-scope-final-2026-12-18.md).
// Compiled against the real types, wired into nothing: every body is TODO(). Not production code.

package com.ditchoom.scopesketch

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Rejected
import com.ditchoom.sansio.Where
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Owns connections, servers, links and pools. Everything opened on it ends when it ends: [shutdown], the end of the
 * [CoroutineScope] it was made from, or the end of a [connectionScope] block. No `@DslMarker`: a connection's block must be
 * able to open on its owner.
 */
class ConnectionScope(
    scope: CoroutineScope,
    /** The config every open on this owner uses unless the open names its own. */
    val config: TransportConfig = TransportConfig.Default,
    /** What a throw in a block or handler opened here cuts, unless the open says otherwise. */
    val onThrow: OnThrow = OnThrow.Cut,
    /** How everything ends when [scope] ends: in the background, after [scope]'s coroutines finished. */
    val whenScopeEnds: Shutdown = Shutdown.Graceful(),
) {
    /** Open, ending (and how), or ended (and what it reported). */
    val state: ScopeState get() = TODO()

    /** A child owner: ends when this one ends, and on its own [shutdown] or [drain]. Never implied. */
    fun group(
        config: TransportConfig = this.config,
        onThrow: OnThrow = this.onThrow,
    ): ConnectionScope = TODO()

    /**
     * Ends everything on this owner [how], waits, and says what did not arrive. Called again, or from another coroutine: one
     * shutdown, the same report; the nearer limit wins and [Shutdown.Immediate] overtakes [Shutdown.Graceful]. A caller that
     * is cancelled leaves; the shutdown goes on.
     */
    suspend fun shutdown(how: Shutdown = Shutdown.Graceful()): ShutdownReport = TODO()

    /** Ends every connection gracefully, spread evenly over [over], each within [each]'s limit. Opens are refused at once. */
    suspend fun drain(
        over: Duration,
        each: Shutdown.Graceful = Shutdown.Graceful(),
    ): ShutdownReport = TODO()

    /** Waits for this owner's end, however it came, and answers its report. */
    suspend fun awaitEnd(): ShutdownReport = TODO()
}

/** [block] with a new owner; when [block] returns, everything opened on it ends gracefully, and this waits for that. */
suspend fun <R> connectionScope(
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    whenCancelled: Shutdown = Shutdown.Graceful(),
    block: suspend ConnectionScope.() -> R,
): R {
    contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
    TODO()
}

/** A nested owner: a child of this one, with its settings unless named. Ends first; this owner's shutdown ends it too. */
suspend fun <R> ConnectionScope.connectionScope(
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    whenCancelled: Shutdown = Shutdown.Graceful(),
    block: suspend ConnectionScope.() -> R,
): R {
    contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
    TODO()
}

sealed interface ScopeState {
    data object Open : ScopeState

    class Ending(
        val how: Shutdown,
        val by: ScopeEnd,
    ) : ScopeState

    class Ended(
        val report: ShutdownReport,
        val by: ScopeEnd,
    ) : ScopeState
}

/** How an owner ends. */
sealed interface Shutdown {
    /**
     * Stop accepting, refuse opens, let handlers finish, send what was written, wait for acks, say goodbye, close; what is
     * left at [within] ends as with [Immediate].
     */
    class Graceful(
        val within: Duration = DEFAULT_WITHIN,
    ) : Shutdown

    /** Wait for nobody: drop our queues, one goodbye, close. A message cut in half resets its stream or connection. */
    data object Immediate : Shutdown

    companion object {
        val DEFAULT_WITHIN: Duration = 10.seconds
    }
}

/** What a throw out of a stream's block or handler cuts. [OnThrow] values work everywhere; [CutConnection] only for streams. */
sealed interface StreamOnThrow {
    /** The stream's whole connection is cut, as if the connection's own block threw. */
    data object CutConnection : StreamOnThrow
}

/** What a throw out of a block or handler cuts: the smallest thing whose code threw. */
sealed interface OnThrow : StreamOnThrow {
    /** The default: the peer sees an error (reset, error code, no clean goodbye) for this thing only. */
    data object Cut : OnThrow

    /** End as if the block had returned. A message cut half way is still cut. */
    data object Finish : OnThrow
}

/** Why an owner ended. Observers see it on every close it asks for. */
sealed interface ScopeEnd {
    data object BlockReturned : ScopeEnd

    data object BlockThrew : ScopeEnd

    data object Cancelled : ScopeEnd

    data object ShutdownCalled : ScopeEnd

    data object Drained : ScopeEnd

    /** The owner this one is a group or a nested scope of ended. */
    class ParentEnded(
        val parent: ScopeEnd,
    ) : ScopeEnd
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

    class Incomplete internal constructor(
        val unfinished: List<Unfinished>,
        val unseen: Int,
    ) : ShutdownReport
}

/** One connection, server or link that ended with something missing. Each protocol has its own, so a TCP ack never makes an MQTT message acked. */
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
    class PeerGone(
        val end: End,
    ) : UnfinishedWhy

    /** The close itself failed, as [failure] says; the rest still closed. */
    class CloseFailed(
        val failure: Failure,
    ) : UnfinishedWhy
}

/** Bytes counted at the end. A layer that cannot see a count says so; it never guesses. */
sealed interface Counted {
    class Known(
        val bytes: ByteCount,
    ) : Counted

    data object NotVisible : Counted
}
