@file:OptIn(ExperimentalAtomicApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.Published
import com.ditchoom.outcome.End
import com.ditchoom.quic.PathChange
import com.ditchoom.quic.PathChanged
import com.ditchoom.quic.PathFailed
import com.ditchoom.quic.PathFailure
import com.ditchoom.quic.QuicEnded
import com.ditchoom.quic.QuicPeerViolated
import com.ditchoom.quic.QuicViolation
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.BufferSeat
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkTotals
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * What one connection tells its observer: its path changes, and its end once with its byte totals. Off until [observe];
 * then each path change is one read and one event, and the end one more.
 */
@Published
internal class EdgeWatch(
    private val marks: TimeSource,
) {
    private val state = AtomicReference<Watched>(Watched.Off)

    /** Any thread, once the connection is handed out: told to [watch]'s observer as about [at] from now on. */
    fun observe(
        watch: Watch.On,
        at: Where.Link,
        memory: BufferFactory,
    ) {
        state.compareAndSet(Watched.Off, Watched.On(watch, at, marks.markNow(), Totals.None, memory))
    }

    /** Inside, as the connection ends: whether its byte totals are wanted, for [totals]. */
    fun wantsTotals(): Boolean = state.load() is Watched.On

    /** Inside, just before [ended]: the connection's UDP payload bytes, [received] and [sent]. */
    fun totals(
        received: Long,
        sent: Long,
    ) {
        val now = state.load()
        if (now is Watched.On) state.compareAndSet(now, Watched.On(now.watch, now.at, now.since, Totals.Read(received, sent), now.memory))
    }

    fun pathChanged(why: PathChange) {
        val now = state.load()
        if (now is Watched.On) now.watch.offer(PathChanged(why, now.at))
    }

    fun pathFailed(why: PathFailure) {
        val now = state.load()
        if (now is Watched.On) now.watch.offer(PathFailed(why, now.at))
    }

    /** Inside: quiche closed the connection itself over the peer, with transport error [code]: told once, as a violation. */
    fun violated(code: Long) {
        val now = state.load()
        if (now is Watched.On) now.watch.offer(QuicPeerViolated(QuicViolation.EngineClosed(code), now.at))
    }

    /** Inside: the connection ended with [end], told with the totals read just before. */
    fun ended(end: End) {
        val now = state.load()
        if (now !is Watched.On) return
        when (val totals = now.totals) {
            is Totals.Read -> told(now, end, totals.received, totals.sent)
            Totals.None -> told(now, end, 0L, 0L)
        }
    }

    /** Its handler threw [cause] after [received] and [sent] bytes: its end is [End.Threw], told before the close's own. */
    fun threw(
        cause: Throwable,
        received: Long,
        sent: Long,
    ) {
        val now = state.load()
        if (now is Watched.On) told(now, End.Threw(cause), received, sent)
    }

    private fun told(
        now: Watched.On,
        end: End,
        received: Long,
        sent: Long,
    ) {
        if (state.compareAndSet(now, Watched.Told)) {
            now.watch.offer(QuicEnded(end, LinkTotals(received.bytes, sent.bytes), now.since.elapsedNow(), now.at))
            // What its memory came to, right after its end: the connection's seat, when somebody observes Buffers.
            BufferSeat.finish(now.memory)
        }
    }
}

private sealed interface Watched {
    object Off : Watched

    class On(
        val watch: Watch.On,
        val at: Where.Link,
        val since: TimeMark,
        val totals: Totals,
        val memory: BufferFactory,
    ) : Watched

    /** The end was told: nothing more is. */
    object Told : Watched
}

private sealed interface Totals {
    object None : Totals

    class Read(
        val received: Long,
        val sent: Long,
    ) : Totals
}
