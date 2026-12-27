@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.RequestUnfinished
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.ScopeState
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.incrementAndFetch

/** The requests a client's end cut, and the end that cut the first. */
internal class Owing(
    val requests: List<RequestUnfinished>,
    val end: End,
)

/** What every connection of a client shares, whatever its origin and version: whether it still lends, and what its end left undone. */
internal class PoolState(
    /** The owner whose end closes the client: what calls after it fail with. */
    val owner: ConnectionScope,
    /** Test hook: runs at the named points of an acquire and a give-back, on the caller's stack. */
    val pause: (Int) -> Unit = Pool.NoPause,
    /** The watch of every call's silence. */
    val silence: SilenceWatch,
) {
    private sealed interface Life {
        object Open : Life

        object Closed : Life
    }

    private val life = AtomicReference<Life>(Life.Open)
    private val late = AtomicLong(0)

    /** The calls waiting for a connection now, and the calls a closed client turned away from that wait: never sent. */
    val waiting = CallSet()
    val refused = CallSet()

    /** The first end that cut a request on a shared connection, and every request so cut. */
    private val cut = AtomicReference(Owing(emptyList(), End.WeClosed(EndCode.None)))

    val isClosed: Boolean get() = life.load() === Life.Closed

    /** No more lending, for good. */
    fun close() = life.store(Life.Closed)

    /** How many events came for an attempt already over, and were refused: 0 unless a connection says more than it should. */
    val refusedLate: Long get() = late.load()

    /** An event for an attempt already over was refused. */
    @Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
    fun refuseLate() {
        val _ = late.incrementAndFetch()
    }

    /** The client's end cut [request], which a shared connection carried, with [end]. */
    fun wasCut(
        request: RequestUnfinished,
        end: End,
    ) {
        while (true) {
            val before = cut.load()
            val next = Owing(before.requests + request, if (before.requests.isEmpty()) end else before.end)
            if (cut.compareAndSet(before, next)) return
        }
    }

    /** What a call made on a closed client fails with: the owner's end when the owner is ending or ended, else a plain close. */
    @OptIn(InternalSocketApi::class, EngineApi::class)
    fun refusal(): Failure =
        when (val now = owner.state) {
            ScopeState.Open -> End.WeClosed(EndCode.None)
            is ScopeState.Ending -> ScopeEnded(now.by)
            is ScopeState.Ended -> ScopeEnded(now.by)
        }

    /** Everything the end cut before any response head came, once every connection is over: [lines] holds what each site's own found. */
    fun owing(lines: List<Owing>): Owing {
        val shared = cut.load()
        val found = ArrayList<RequestUnfinished>()
        var firstEnd: End = End.WeClosed(EndCode.None)
        for (some in lines + shared) {
            if (found.isEmpty() && some.requests.isNotEmpty()) firstEnd = some.end
            found.addAll(some.requests)
        }
        // A call that waited for a connection when the end came was never sent: safe to send again whatever its method.
        val named = HashSet<Long>()
        for (r in found) named.add(r.id)
        for (call in waiting.snapshot() + refused.snapshot()) if (named.add(call)) found.add(RequestUnfinished.NotSent(call))
        return Owing(found, firstEnd)
    }
}
