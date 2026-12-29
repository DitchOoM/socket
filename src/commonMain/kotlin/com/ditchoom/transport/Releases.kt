@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.io.Begins
import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.startOwed
import com.ditchoom.io.within
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.selects.select
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * The owner of what an open gives back: a dial's connection that no interceptor answered, a stream, a response, a session. Each runs on
 * [dispatcher] in a job of this owner and nobody waits for it, so the caller's answer is not held by a close. A release that throws is told to
 * [watch]'s observer as [ScopeReleaseThrew] and reaches no uncaught handler: the owner's jobs are supervised and the owner has a handler that
 * says it. [end] is how the client that owns this ends them: it waits for them within the bound its own close has, and cuts what is left.
 *
 * One per [TransportConfig] (what a config's own opens give back), and one per [ConnectionScope] (ended with it).
 */
@InternalSocketApi
@OptIn(ExperimentalAtomicApi::class, InternalIoApi::class)
class Releases(
    private val dispatcher: kotlinx.coroutines.CoroutineDispatcher,
    private val watch: Watch,
    private val clocks: Clocks = Clocks.System,
) {
    private val at = Where.Session("releases#${serials.incrementAndFetch()}")

    // Made at the first release: a config that nothing is given back to costs this object and nothing else.
    private val scope: CoroutineScope by lazy {
        CoroutineScope(
            SupervisorJob() + dispatcher + CoroutineName("releases") +
                CoroutineExceptionHandler { _, thrown -> watch.tell(Scopes, Level.Warning) { ScopeReleaseThrew(at, thrown) } },
        )
    }

    /** Runs [release] in this owner, nobody waiting; one that throws is told to the observer. It begins also for a caller that was cancelled. */
    fun give(release: suspend () -> Unit) {
        scope.startOwed(begins = Begins.Always, work = release) { }.let { }
    }

    /**
     * Ends what was given: [Shutdown.Graceful] waits for the releases that still run up to its limit, [Shutdown.Immediate] does not wait;
     * then what is left is cancelled. The limit is the caller's own close bound, none is added here. Releases given after this are cancelled
     * at their first wait.
     */
    suspend fun end(how: Shutdown) {
        val job = scope.coroutineContext[Job] ?: return
        when (how) {
            Shutdown.Immediate -> Unit
            is Shutdown.Graceful ->
                clocks.monotonic.within(how.within, { }) {
                    while (true) job.children.firstOrNull()?.join() ?: break
                }
        }
        job.cancel()
    }

    /** As [end], for an owner whose end may be moved nearer while it waits: the releases have until [cut] is over. */
    internal suspend fun endBy(cut: Job) {
        val job = scope.coroutineContext[Job] ?: return
        while (!cut.isCompleted) {
            val running = job.children.firstOrNull() ?: break
            select {
                running.onJoin { }
                cut.onJoin { }
            }
        }
        job.cancel()
    }

    /** How many releases still run. */
    val running: Int get() = scope.coroutineContext[Job]?.children?.count() ?: 0

    private companion object {
        val serials = AtomicLong(0)
    }
}
