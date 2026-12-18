@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, InternalHttpApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.HttpUnfinished
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.OwnedEnd
import com.ditchoom.transport.Placed
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.UnfinishedWhy
import com.ditchoom.transport.shutdownReportOf
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * One origin's pool as its owner holds it: one place in the owner's table, however many connections the pool has (the pool is a
 * group of its owner). Every end may come twice or at once (the owner's, then [Http.shutdown]): the first to finish reports, a later
 * one answers [OwnedEnd.Clean].
 */
@OptIn(ExperimentalAtomicApi::class)
internal class OwnedHttp(
    private val core: HttpCore,
    override val at: Where.Link,
    override val onThrow: OnThrow,
) : Owned {
    private val held = AtomicReference<Placement>(Placement.Nowhere)
    private val finished = AtomicBoolean(false)

    private sealed interface Placement {
        object Nowhere : Placement

        class Held(
            val owner: ConnectionScope,
            val place: Placed,
        ) : Placement
    }

    /**
     * Puts this pool on [owner]. An owner that began ending meanwhile takes none: the pool is closed at once, and every call on it
     * fails.
     */
    fun takenOnto(owner: ConnectionScope) {
        val place = owner.admit(this)
        if (place == null) {
            core.pool.stopLending()
            finish { UnfinishedWhy.Immediate }
        } else {
            held.store(Placement.Held(owner, place))
        }
    }

    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): OwnedEnd = graceful(CloseAsker.Owner(by), within)

    private suspend fun graceful(
        asker: CloseAsker,
        within: Duration,
    ): OwnedEnd {
        core.pool.stopLending(within, asker)
        core.pool.awaitPumps()
        return finish { UnfinishedWhy.PeerGone(it.end) }
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): OwnedEnd {
        core.pool.cutAll()
        core.pool.awaitPumps()
        return finish { why }
    }

    /** Over: the pool leaves its owner, its coroutines end, its error bodies are released. [why] says what cut what the pool still owed. */
    private fun finish(why: (Pool.Owing) -> UnfinishedWhy): OwnedEnd {
        val was = held.exchange(Placement.Nowhere)
        if (was is Placement.Held) was.owner.leave(was.place)
        if (!finished.compareAndSet(expectedValue = false, newValue = true)) return OwnedEnd.Clean
        val owing = core.pool.owing()
        core.scope.cancel()
        core.evidence.close()
        if (owing.requests.isEmpty()) return OwnedEnd.Clean
        return OwnedEnd.of(HttpUnfinished(at, why(owing), owing.requests))
    }

    /** This origin ending alone, [how]: its own report; it leaves its owner. */
    suspend fun closeAlone(how: Shutdown): ShutdownReport {
        val end =
            when (how) {
                Shutdown.Immediate -> endImmediately(ScopeEnd.ShutdownCalled, UnfinishedWhy.Immediate)
                is Shutdown.Graceful ->
                    withTimeoutOrNull(how.within) { graceful(CloseAsker.App, how.within) }
                        ?: withContext(NonCancellable) { endImmediately(ScopeEnd.ShutdownCalled, UnfinishedWhy.LimitReached) }
            }
        return shutdownReportOf(end.unfinished, end.unseen)
    }

    override fun toString(): String = "OwnedHttp($at)"
}
