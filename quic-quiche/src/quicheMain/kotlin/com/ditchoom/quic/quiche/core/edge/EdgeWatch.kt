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
import com.ditchoom.quic.PeerAnswersAgain
import com.ditchoom.quic.PeerNotAnswering
import com.ditchoom.quic.QuicEnded
import com.ditchoom.quic.QuicPeerViolated
import com.ditchoom.quic.QuicUnfinishedTold
import com.ditchoom.quic.QuicViolation
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.BufferSeat
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkTotals
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * What one connection tells its observer: its path changes, and its end once with its byte totals. Off until [observe];
 * then each path change is one read and one event, and the end one more.
 */
@Published
internal class EdgeWatch(
    marks: TimeSource,
    /** What is known of a VPN beside the connection. */
    private val beside: BesideWatch = BesideWatch.None,
) {
    private val state = AtomicReference<Watched>(Watched.Off)
    private val born: TimeMark = marks.markNow()

    /** Any thread: whether the connection lies beside a VPN it may not go around, and is not in there yet. */
    fun isBesideVpn(): Boolean =
        when (beside) {
            is BesideWatch.None -> false
            is VpnBeside -> beside.isThere()
        }

    /** Tells the observer of a VPN beside the connection that was not told yet: whoever comes second asks for it, the watch of the network or the observer. */
    fun tellOfVpn() {
        val now = state.load()
        when (beside) {
            is BesideWatch.None -> Unit
            is VpnBeside -> if (now is Watched.On) beside.tell(now.watch, now.at)
        }
    }

    /**
     * Any thread, once the connection is handed out: told to [watch]'s observer as about [at] from now on. A connection
     * that ended before it was handed out has its end told here, so a listener's accepted connection, told by its
     * observer to have begun, is always told to have ended. [marks] is the clock its lifetime is measured on.
     */
    fun observe(
        watch: Watch.On,
        at: Where.Link,
        memory: BufferFactory,
        marks: TimeSource,
    ) {
        while (true) {
            when (val now = state.load()) {
                Watched.Off -> if (state.compareAndSet(now, Watched.On(watch, at, marks.markNow(), Totals.None, memory))) return tellOfVpn()
                is Watched.EndedUnwatched ->
                    if (state.compareAndSet(now, Watched.Told(watch, at))) {
                        // Its byte totals were not read: nobody watched when it ended, so they are told as none.
                        told(watch, at, publicEndOf(now.end).asEnd(), 0L, 0L, now.lifetime, memory)
                        return
                    }
                is Watched.On, is Watched.Told -> return
            }
        }
    }

    /** A close the app asked ended with [unfinished] left: each is told in its own typed account, once the connection's end was. */
    fun reported(unfinished: List<Unfinished>) {
        when (val now = state.load()) {
            is Watched.On -> for (one in unfinished) now.watch.offer(QuicUnfinishedTold(now.at, one))
            is Watched.Told -> for (one in unfinished) now.watch.offer(QuicUnfinishedTold(now.at, one))
            Watched.Off, is Watched.EndedUnwatched -> Unit
        }
    }

    /** Inside, as the connection ends: whether its byte totals are wanted, for [totals]. */
    fun wantsTotals(): Boolean = state.load() is Watched.On

    /** Inside, just before [ended]: the connection's UDP payload bytes, [received] and [sent]. */
    fun totals(
        received: Long,
        sent: Long,
    ) {
        val now = state.load()
        if (now is Watched.On) {
            state
                .compareAndSet(
                    now,
                    Watched.On(now.watch, now.at, now.since, Totals.Read(received, sent), now.memory),
                ).let { }
        }
    }

    fun pathChanged(why: PathChange) {
        val now = state.load()
        if (now is Watched.On) now.watch.offer(PathChanged(why, now.at))
    }

    fun pathFailed(why: PathFailure) {
        val now = state.load()
        if (now is Watched.On) now.watch.offer(PathFailed(why, now.at))
    }

    fun peerSilent(silentFor: Duration) {
        val now = state.load()
        if (now is Watched.On) now.watch.offer(PeerNotAnswering(silentFor, now.at))
    }

    fun peerAnswers(after: Duration) {
        val now = state.load()
        if (now is Watched.On) now.watch.offer(PeerAnswersAgain(after, now.at))
    }

    /** Inside: quiche closed the connection itself over the peer, with transport error [code]: told once, as a violation. */
    fun violated(code: Long) {
        val now = state.load()
        if (now is Watched.On) now.watch.offer(QuicPeerViolated(QuicViolation.EngineClosed(code), now.at))
    }

    /** Inside: the connection ended with [end], told with the totals read just before. */
    fun ended(end: ConnEnd) {
        while (true) {
            when (val now = state.load()) {
                is Watched.On ->
                    when (val totals = now.totals) {
                        is Totals.Read -> told(now, publicEndOf(end).asEnd(), totals.received, totals.sent)
                        Totals.None -> told(now, publicEndOf(end).asEnd(), 0L, 0L)
                    }
                // Nobody watches yet: the end waits for whoever does, which is told it when it comes.
                Watched.Off -> if (state.compareAndSet(now, Watched.EndedUnwatched(end, born.elapsedNow()))) return else continue
                is Watched.EndedUnwatched, is Watched.Told -> Unit
            }
            return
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
        if (state.compareAndSet(
                now,
                Watched.Told(now.watch, now.at),
            )
        ) {
            told(now.watch, now.at, end, received, sent, now.since.elapsedNow(), now.memory)
        }
    }

    private fun told(
        watch: Watch.On,
        at: Where.Link,
        end: End,
        received: Long,
        sent: Long,
        lifetime: Duration,
        memory: BufferFactory,
    ) {
        watch.offer(QuicEnded(end, LinkTotals(received.bytes, sent.bytes), lifetime, at))
        // What its memory came to, right after its end: the connection's seat, when somebody observes Buffers.
        BufferSeat.finish(memory)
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

    /** It ended before anyone watched: [end] after [lifetime] waits for [observe], which tells it. */
    class EndedUnwatched(
        val end: ConnEnd,
        val lifetime: Duration,
    ) : Watched

    /** The end was told: nothing more is of it, but what a close left is still told to [watch]. */
    class Told(
        val watch: Watch.On,
        val at: Where.Link,
    ) : Watched
}

private sealed interface Totals {
    object None : Totals

    class Read(
        val received: Long,
        val sent: Long,
    ) : Totals
}
