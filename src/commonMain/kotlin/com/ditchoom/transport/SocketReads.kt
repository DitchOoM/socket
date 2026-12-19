@file:OptIn(
    InternalSocketApi::class,
    ExperimentalSansIoApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
    com.ditchoom.io.InternalIoApi::class,
)

package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoopSink
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.asTimeSource
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.LeaseTable
import com.ditchoom.io.chunk.Leases
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import com.ditchoom.tcp.LinkStats
import com.ditchoom.tcp.NoLimitReason
import com.ditchoom.tcp.Tcp
import com.ditchoom.tcp.TcpOwnership
import com.ditchoom.tcp.UnsentLimitMoved
import com.ditchoom.tcp.UnsentLimitUnavailable
import com.ditchoom.tcp.UnsentWait
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration

/**
 * The [ChunkedReads] of a socket: what a [SocketException] means for the link, and what the link counts for its observer.
 */
@InternalSocketApi
class SocketReads(
    source: ChunkReads,
    leases: LeaseTable = Leases,
    unreadBound: ByteCount = DEFAULT_MAX_FRAME_BYTES,
    clock: Clock = MonotonicClock,
    private val memory: BufferFactory = BufferPool.io,
) : ChunkedReads(source, leases, unreadBound, clock, memory),
    LateLoopSink {
    private val marks = clock.asTimeSource()

    /** The clock this link's waits and its loop callbacks are measured on. */
    val receiveClock: Clock = clock

    /** The memory this link's receive buffers and replies come from: the injected factory, never a global. */
    val receiveMemory: BufferFactory get() = memory

    /** What this link counts for its observer: [LinkTally.Off] unless one watches. Set once, before the link is handed out. */
    internal var tally: LinkTally = LinkTally.Off
        private set

    /**
     * How long a frame handler may hold the connection's thread before it is reported as [StepHeld]: the config's [SlowStep],
     * in nanoseconds; never ([Long.MAX_VALUE]) unless an observer watches. Set with the tally, before the link is handed out.
     */
    var heldBoundNanos: Long = Long.MAX_VALUE
        private set

    /**
     * Counts this link's bytes from now on, and tells its end to [watch] as about [at] when it closes. When the link's memory is a
     * [BufferSeat], it is named [at] too, and what it still holds out is told right after the end.
     */
    fun observe(
        watch: Watch,
        at: Where.Link,
        slowStep: SlowStep = SlowStep.Allowed,
    ) {
        if (watch !is Watch.On) return
        heldBoundNanos =
            when (slowStep) {
                is SlowStep.Over -> slowStep.bound.inWholeNanoseconds
                SlowStep.Allowed -> Long.MAX_VALUE
            }
        BufferSeat.name(memory, at)
        tally = LinkTally.On(LinkEnd(marks).also { it.arm(watch, at) }, memory, watch, at)
        tellUnavailable()
    }

    private val unavailable = AtomicReference<NoLimitReason?>(null)
    private val unavailableTold = AtomicBoolean(false)

    /**
     * This connection has no unsent limit, for [why] (it behaves as before): told once to the observer, now when one watches
     * and else when one is attached. Set by the transport that made the connection, before it is handed out.
     */
    fun limitUnavailable(why: NoLimitReason) {
        unavailable.store(why)
        tellUnavailable()
    }

    private fun tellUnavailable() {
        val counted = tally
        val why = unavailable.load()
        if (counted is LinkTally.On && why != null && unavailableTold.compareAndSet(expectedValue = false, newValue = true)) {
            counted.watch.tell(Tcp, Level.Info) { UnsentLimitUnavailable(counted.at, why) }
        }
    }

    /** The limit moved to [limit] ([rate] bytes a second over a cycle, [absence] of it unattended): told at Debug when watched. */
    fun unsentLimitMoved(
        limit: Long,
        rate: Long,
        absence: Duration,
    ) {
        val counted = tally
        if (counted is LinkTally.On) counted.watch.tell(Tcp, Level.Debug) { UnsentLimitMoved(counted.at, limit.bytes, rate.bytes, absence) }
    }

    /** A write begins to wait on the limit with [unsent] bytes in the kernel's queue: told at Debug when watched. */
    fun unsentWait(
        unsent: Long,
        limit: Long,
    ) {
        val counted = tally
        if (counted is LinkTally.On) {
            counted.noteUnsent(unsent)
            counted.watch.tell(Tcp, Level.Debug) { UnsentWait(counted.at, unsent.bytes, limit.bytes) }
        }
    }

    /** Whether an observer watches this connection, so the owner of its queue takes a kernel snapshot only then. */
    val watched: Boolean get() = tally is LinkTally.On

    /** [unsent] bytes were in the kernel's queue: kept for the connection's peak when watched. */
    fun unsentSeen(unsent: Long) {
        val counted = tally
        if (counted is LinkTally.On) counted.noteUnsent(unsent)
    }

    /** [by] asked the link to close, and it waits for [waits]: told once to the observer, when one watches. */
    fun closeAsked(
        by: CloseAsker,
        waits: CloseWaits,
    ) {
        val counted = tally
        if (counted is LinkTally.On && counted.asked.compareAndSet(expectedValue = false, newValue = true)) {
            counted.watch.tell(Tcp, Level.Info) { SocketCloseAsked(counted.at, by, waits) }
        }
    }

    /** Our end said goodbye as [outcome] says: told to the observer, one check when nobody watches. */
    fun goodbye(outcome: GoodbyeOutcome) {
        val counted = tally
        if (counted is LinkTally.On) counted.end.tell { at -> Goodbye(outcome, counted.bytesOut.load().bytes, at) }
    }

    /**
     * A loop callback (see [receiveFrames]) held its thread for [held], over the [bound] it is allowed: told to the observer as
     * [StepHeld] at [StepSite.LoopCallback], nothing when none watches.
     */
    fun loopCallbackHeld(
        held: kotlin.time.Duration,
        bound: kotlin.time.Duration,
    ) {
        val counted = tally
        if (counted is LinkTally.On) counted.end.tell { at -> StepHeld(StepSite.LoopCallback, held, bound, at) }
    }

    /** The loop that serves this link ran a deadline late ([report]): told to the observer as [LoopLate], nothing when none watches. */
    override fun late(report: LateLoop) {
        val counted = tally
        if (counted is LinkTally.On) counted.end.tell { at -> LoopLate(report.late, report.bound, at) }
    }

    /** [count] bytes of replies left through [receiveFrames]: counted as sent for the observer, as the send verbs count theirs. */
    fun repliesSent(count: Long) {
        val counted = tally
        if (counted is LinkTally.On) {
            counted.bytesOut.addAndFetch(count)
            counted.writes.addAndFetch(1L)
        }
    }

    /** The link's handler threw [cause]: its end is [End.Threw], told now, before the close that follows. */
    fun threw(cause: Throwable) {
        val counted = tally
        if (counted is LinkTally.On) counted.told(End.Threw(cause))
    }

    override fun failureOf(thrown: Throwable): Failure? = (thrown as? SocketException)?.asFailure(ourSide)

    override fun closed(end: End) {
        val counted = tally
        if (counted is LinkTally.On) counted.told(end)
        val seen = ended.compareAndSet(null, end)
        if (seen) hook.exchange(null)?.invoke(end)
    }

    private val ended = AtomicReference<End?>(null)
    private val hook = AtomicReference<((End) -> Unit)?>(null)

    /**
     * Runs [then] once, when this link is over (its final close ran), with how it ended; at once, on the caller's thread, when it
     * already is. One hook: the connection's owner. Any thread; [then] must not suspend or block.
     */
    fun onEnded(then: (End) -> Unit) {
        hook.store(then)
        // The end may have come between the two steps: whoever takes the hook runs it, so it runs once.
        val over = ended.load()
        if (over != null) hook.exchange(null)?.invoke(over)
    }

    private val holder = AtomicReference<TcpOwnership?>(null)

    /** What the connection's owner holds of it: set once, when the connection is taken onto an owner; null until then. */
    val ownership: TcpOwnership? get() = holder.load()

    /** The connection is [owner]'s from now on. */
    fun heldBy(owner: TcpOwnership) {
        holder.store(owner)
    }

    /** What this link's facts are named by, once an observer watches it. */
    val observedAt: Where.Link? get() = (tally as? LinkTally.On)?.at

    /**
     * [bytes], an owned read's, counted when an observer watches. Called inside the transport's read, after its own
     * resumption: counting here in [owned] measured +128 B a read under C2, observed or not (the read gains a frame).
     */
    override fun counted(bytes: ReadBuffer) {
        val counted = tally
        if (counted is LinkTally.On) {
            counted.bytesIn.addAndFetch(bytes.remaining().toLong())
            counted.reads.addAndFetch(1L)
        }
    }

    /** What this link counted so far, or [LinkStats.NotCounted] when no observer watches it. Any thread. */
    fun stats(): LinkStats {
        val counted = tally
        return if (counted is LinkTally.On) {
            LinkStats.Counted(counted.bytesIn.load().bytes, counted.bytesOut.load().bytes, counted.reads.load(), counted.writes.load())
        } else {
            LinkStats.NotCounted
        }
    }
}

/** What an observed link counts: nothing ([Off]), or its bytes each way and its [end]. */
internal sealed class LinkTally {
    object Off : LinkTally()

    class On(
        val end: LinkEnd,
        val memory: BufferFactory,
        val watch: Watch.On,
        val at: Where.Link,
    ) : LinkTally() {
        /** Whether a close was asked of this link already: it is told once. */
        val asked = AtomicBoolean(false)

        val bytesIn = AtomicLong(0L)
        val bytesOut = AtomicLong(0L)
        val reads = AtomicLong(0L)
        val writes = AtomicLong(0L)

        /** The most unsent bytes the kernel held for this link, as its seat saw them. */
        private val peakUnsent = AtomicLong(0L)

        fun noteUnsent(unsent: Long) {
            while (true) {
                val seen = peakUnsent.load()
                if (unsent <= seen || peakUnsent.compareAndSet(seen, unsent)) return
            }
        }

        /** The link ended with [end]: told once, with the counts so far. */
        fun told(end: End) {
            this.end.end(end, bytesIn.load(), bytesOut.load(), peakUnsent.load())
            BufferSeat.finish(memory)
        }
    }
}

/** The scoped reads of a socket that answers [source]'s buffers. */
@Suppress("ktlint:standard:function-naming")
@InternalSocketApi
fun ScopedReads(
    source: ChunkReads,
    leases: LeaseTable = Leases,
    unreadBound: ByteCount = DEFAULT_MAX_FRAME_BYTES,
): SocketReads = SocketReads(source, leases, unreadBound)

/** The scoped reads of a socket that answers [source]'s buffers, its bounded waits measured on [clock]. */
@Suppress("ktlint:standard:function-naming")
@InternalSocketApi
fun ScopedReads(
    source: ChunkReads,
    leases: LeaseTable,
    unreadBound: ByteCount,
    clock: Clock,
    memory: BufferFactory = BufferPool.io,
): SocketReads = SocketReads(source, leases, unreadBound, clock, memory)

/** The app asked this socket's link to close, waiting for [waits]: told to the observer of a watched [SocketReads], else nothing. */
@InternalSocketApi
fun com.ditchoom.io.ScopedReads.askedClose(
    waits: CloseWaits,
    by: CloseAsker = CloseAsker.App,
) {
    // The end is ours from the ask, before anything told or waited for: a read that meets the peer's cut meanwhile answers ours.
    if (this is ChunkedReads) closing()
    if (this is SocketReads) closeAsked(by, waits)
}

/**
 * The app's graceful close of a socket whose link is [this] and whose reads are [reads]: what is owed leaves first, in the
 * background, and then [closeNow] closes the link; with nothing owed it closes at once. The ask is told to the observer of
 * [reads] before the background close can start, with what the close waits for.
 */
@InternalSocketApi
suspend fun com.ditchoom.io.ScopedSends.closeGracefully(
    reads: com.ditchoom.io.ScopedReads,
    policy: com.ditchoom.io.Deadline,
    closeNow: suspend () -> Unit,
) {
    if (closeAfterFlush(policy, owed = { reads.askedClose(CloseWaits.OwedWrites) }, then = closeNow)) return
    reads.askedClose(CloseWaits.Nothing)
    closeNow()
}
