@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    EngineApi::class,
    InternalSocketApi::class,
    ExperimentalSansIoApi::class,
    InternalHttpApi::class,
)

package com.ditchoom.http.client

import com.ditchoom.http.HttpUnfinished
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.after
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.OwnedEnd
import com.ditchoom.transport.Placed
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.shutdownReportOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * A client as its owner holds it: one place in the owner's table, however many origins and connections it has (it is a group of its
 * owner). Every end may come twice or at once (the owner's, then [HttpClient.shutdown]): the first to finish reports, a later one answers
 * [OwnedEnd.Clean].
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
            core.stopLending()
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
        core.stopLending(within, asker)
        core.awaitPumps()
        return finish { UnfinishedWhy.PeerGone(it.end) }
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): OwnedEnd {
        core.cutAll()
        core.awaitPumps()
        return finish { why }
    }

    /** Over: the pool leaves its owner, its coroutines end, its error bodies are released. [why] says what cut what the pool still owed. */
    private fun finish(why: (Owing) -> UnfinishedWhy): OwnedEnd {
        val was = held.exchange(Placement.Nowhere)
        val end = endOf(why)
        if (was is Placement.Held) was.owner.leave(was.place, end)
        return end
    }

    private fun endOf(why: (Owing) -> UnfinishedWhy): OwnedEnd {
        if (!finished.compareAndSet(expectedValue = false, newValue = true)) return OwnedEnd.Clean
        val owing = core.owing()
        core.scope.cancel()
        core.evidence.close()
        core.exchanges.release()
        core.inflaters.close()
        core.pipes.ended()
        if (owing.requests.isEmpty()) return OwnedEnd.Clean
        return OwnedEnd.of(HttpUnfinished(at, why(owing), owing.requests))
    }

    /** A graceful end of this origin alone, as it runs: what cuts it ([cutoff]) and the one report every caller of the end gets. */
    private class Ending {
        val cutoff = CompletableDeferred<UnfinishedWhy>()
        val report = CompletableDeferred<ShutdownReport>()
    }

    /** How the wait of a graceful end came out: it finished, or something cut it for [why]. */
    private sealed interface Waited {
        object Finished : Waited

        class Cut(
            val why: UnfinishedWhy,
        ) : Waited
    }

    private val ending = Ending()
    private val gracefulStarted = AtomicBoolean(false)

    /**
     * This origin ending alone, [how]: its own report; it leaves its owner. An immediate end that comes while a graceful one runs
     * overtakes it: the connections are cut at once, the report says [UnfinishedWhy.Overtaken], and both callers get that one report.
     */
    suspend fun closeAlone(how: Shutdown): ShutdownReport =
        when (how) {
            Shutdown.Immediate ->
                if (gracefulStarted.load()) {
                    // A graceful end is running or done: this one overtakes it, and both answer with its one report.
                    ending.cutoff.complete(UnfinishedWhy.Overtaken)
                    ending.report.await()
                } else {
                    shutdownReportOf(endImmediately(ScopeEnd.ShutdownCalled, UnfinishedWhy.Immediate))
                }
            is Shutdown.Graceful ->
                if (!gracefulStarted.compareAndSet(expectedValue = false, newValue = true)) {
                    ending.report.await()
                } else {
                    try {
                        gracefulOrCut(how).also { ending.report.complete(it) }
                    } catch (e: Throwable) {
                        ending.report.cancel()
                        throw e
                    }
                }
        }

    private fun shutdownReportOf(end: OwnedEnd): ShutdownReport = shutdownReportOf(end.unfinished, end.unseen)

    /** The graceful end, until its limit passes or the [Ending.cutoff] says an immediate one overtook it; then what is left is cut. */
    private suspend fun gracefulOrCut(how: Shutdown.Graceful): ShutdownReport =
        coroutineScope {
            // The clock's own one-shot, not a coroutine that sleeps: a clock that cannot end a sleep (a simulation's) leaves nothing to wait for.
            val clock = core.dials.clock
            val limit = clock.wakeAt(clock.now().after(how.within), coroutineContext) { ending.cutoff.complete(UnfinishedWhy.LimitReached) }
            val attempt = async(start = CoroutineStart.UNDISPATCHED) { graceful(CloseAsker.App, how.within) }
            val waited: Waited =
                select {
                    attempt.onAwait { Waited.Finished }
                    ending.cutoff.onAwait { Waited.Cut(it) }
                }
            limit.cancel()
            when (waited) {
                Waited.Finished -> shutdownReportOf(attempt.await())
                is Waited.Cut -> {
                    attempt.cancelAndJoin()
                    withContext(NonCancellable) { shutdownReportOf(endImmediately(ScopeEnd.ShutdownCalled, waited.why)) }
                }
            }
        }

    override fun toString(): String = "OwnedHttp($at)"
}
