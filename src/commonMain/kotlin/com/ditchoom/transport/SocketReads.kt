@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.asTimeSource
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.LeaseTable
import com.ditchoom.io.chunk.Leases
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import kotlin.concurrent.atomics.AtomicLong

/**
 * The [ChunkedReads] of a socket: what a [SocketException] means for the link, and what the link counts for its observer.
 */
@InternalSocketApi
class SocketReads(
    source: ChunkReads,
    leases: LeaseTable = Leases,
    unreadBound: ByteCount = DEFAULT_MAX_FRAME_BYTES,
    clock: Clock = MonotonicClock,
    memory: BufferFactory = BufferPool.io,
) : ChunkedReads(source, leases, unreadBound, clock, memory) {
    private val marks = clock.asTimeSource()

    /** What this link counts for its observer: [LinkTally.Off] unless one watches. Set once, before the link is handed out. */
    internal var tally: LinkTally = LinkTally.Off
        private set

    /** Counts this link's bytes from now on, and tells its end to [watch] as about [at] when it closes. */
    fun observe(
        watch: Watch,
        at: Where.Link,
    ) {
        if (watch !is Watch.On) return
        tally = LinkTally.On(LinkEnd(marks).also { it.arm(watch, at) })
    }

    /** Our end said goodbye as [outcome] says: told to the observer, one check when nobody watches. */
    fun goodbye(outcome: GoodbyeOutcome) {
        val counted = tally
        if (counted is LinkTally.On) counted.end.tell { at -> Goodbye(outcome, counted.bytesOut.load().bytes, at) }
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
    }

    /**
     * [bytes], an owned read's, counted when an observer watches. Called inside the transport's read, after its own
     * resumption: counting here in [owned] measured +128 B a read under C2, observed or not (the read gains a frame).
     */
    override fun counted(bytes: ReadBuffer) {
        val counted = tally
        if (counted is LinkTally.On) counted.bytesIn.addAndFetch(bytes.remaining().toLong())
    }
}

/** What an observed link counts: nothing ([Off]), or its bytes each way and its [end]. */
internal sealed class LinkTally {
    object Off : LinkTally()

    class On(
        val end: LinkEnd,
    ) : LinkTally() {
        val bytesIn = AtomicLong(0L)
        val bytesOut = AtomicLong(0L)

        /** The link ended with [end]: told once, with the counts so far. */
        fun told(end: End) = this.end.end(end, bytesIn.load(), bytesOut.load())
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
