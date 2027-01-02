@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import kotlin.time.Duration

/**
 * What an owner needs of a connection, server, link or pool it owns. Each transport implements it for its own connections
 * (TCP, QUIC, the datagram link, the HTTP pool); the owner never learns what they are. The owner calls these on its own
 * background scope, never from a read, a write or a handler, and each call answers what it left undelivered in the
 * transport's own `Unfinished` type. Each end may be called more than once, also at the same time (the app closes the
 * connection while the owner ends it): the first one does the work, a later one adds nothing and tells that first end's report again (never a claim of its own, such as
 * [ShutdownReport.Clean.Confirmed], that nobody checked). The owner counts a connection once: through `leave(place, report)` when the
 * connection's own end came before the owner took it, else through the end the owner asked for.
 */
@EngineApi
interface Owned {
    /** What the connection's facts are named by (`tcp#12`). */
    val at: Where.Link

    /** What a throw out of this connection's block or handler does, resolved once at open. */
    val onThrow: OnThrow

    /**
     * Ends gracefully: say what was written, wait for acks, say goodbye, close. The owner cancels this call at its limit
     * and then calls [endImmediately], so it must give way to cancellation. [within] is the limit, for a layer that has a
     * wait of its own to bound.
     */
    suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): ShutdownReport

    /** Ends at once: drops what is queued, tries one goodbye, closes. [why] is what an `Unfinished` it answers says. */
    suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): ShutdownReport

    /** Ends because the code of the owner's block threw: as [onThrow] says. */
    suspend fun endAfterThrow(by: ScopeEnd): ShutdownReport =
        when (onThrow) {
            OnThrow.Cut -> endImmediately(by, UnfinishedWhy.Cut)
            OnThrow.Finish -> endGracefully(by, Shutdown.DEFAULT_WITHIN)
        }
}

/** Whether this end is a drain's, or a drain's parent end ([ScopeEnd.ParentEnded]): the end where a connection says its own "please move". */
@InternalSocketApi
fun ScopeEnd.isDrain(): Boolean =
    when (this) {
        ScopeEnd.Drained -> true
        is ScopeEnd.ParentEnded -> parent.isDrain()
        else -> false
    }
