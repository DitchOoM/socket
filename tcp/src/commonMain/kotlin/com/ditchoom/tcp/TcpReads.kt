@file:OptIn(
    InternalSocketApi::class,
    ExperimentalSansIoApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.LeaseTable
import com.ditchoom.io.chunk.Leases
import com.ditchoom.outcome.End
import com.ditchoom.sansio.LayerLane
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.PassNumber
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.tell
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkCounted
import com.ditchoom.transport.LinkWatch
import com.ditchoom.transport.SocketReads
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration

/**
 * The [SocketReads] of a TCP connection: what the shared socket reads know of a link, and what only TCP has: the unsent limit
 * the connection keeps in the kernel's send queue, the owner it is taken onto, and the counters [TcpConnection.stats] reads.
 */
@InternalSocketApi
open class TcpReads(
    source: ChunkReads,
    leases: LeaseTable = Leases,
    unreadBound: ByteCount = DEFAULT_MAX_FRAME_BYTES,
    clock: Clock = MonotonicClock,
    memory: BufferFactory = BufferPool.io,
) : SocketReads(source, leases, unreadBound, clock, memory),
    HandoffSink {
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

    override fun attached() = tellUnavailable()

    private fun tellUnavailable() {
        val why = unavailable.load()
        val link = linkWatch
        if (link is LinkWatch.Watched && why != null && unavailableTold.compareAndSet(expectedValue = false, newValue = true)) {
            link.watch.tell(Tcp, Level.Info) { UnsentLimitUnavailable(link.at, why) }
        }
    }

    /** The limit moved to [limit] ([rate] bytes a second over a cycle, [absence] of it unattended): told at Debug when watched. */
    fun unsentLimitMoved(
        limit: Long,
        rate: Long,
        absence: Duration,
    ) {
        val link = linkWatch
        if (link is LinkWatch.Watched) link.watch.tell(Tcp, Level.Debug) { UnsentLimitMoved(link.at, limit.bytes, rate.bytes, absence) }
    }

    /** A write begins to wait on the limit with [unsent] bytes in the kernel's queue: told at Debug when watched. */
    fun unsentWait(
        unsent: Long,
        limit: Long,
    ) {
        val link = linkWatch
        if (link is LinkWatch.Watched) {
            unsentSeen(unsent)
            link.watch.tell(Tcp, Level.Debug) { UnsentWait(link.at, unsent.bytes, limit.bytes) }
        }
    }

    override val ask: HandoffAsk
        get() {
            val link = linkWatch
            return if (link is LinkWatch.Watched && link.watch.wants(Tcp, Level.Debug)) HandoffAsk.Wanted else HandoffAsk.NotWanted
        }

    /** A hand-off point of this link's loop and its callers ([kind]): told as [LoopHandoff] at Debug when watched. */
    override fun told(
        kind: HandoffKind,
        loopPass: Long,
        thread: String,
    ) {
        val link = linkWatch
        if (link is LinkWatch.Watched) link.watch.tell(Tcp, Level.Debug) { LoopHandoff(link.at, kind, PassNumber(loopPass), Shown(thread)) }
    }

    private val tap = AtomicReference<TcpTap>(TcpTap.Off)

    /** From now on this link's bytes, sends and end are told to [lane] (a recording). Set once, before the link is handed out. */
    internal fun recordTo(lane: LayerLane) {
        tap.store(TcpTap.On(lane))
    }

    override fun counted(bytes: ReadBuffer) {
        super.counted(bytes)
        tap.load().arrived(bytes)
    }

    override fun wrote(count: Long) = tap.load().sent(count)

    override fun closed(end: End) {
        super.closed(end)
        tap.load().ended(end)
    }

    private val holder = AtomicReference<TcpOwnership?>(null)

    /** What the connection's owner holds of it: set once, when the connection is taken onto an owner; null until then. */
    val ownership: TcpOwnership? get() = holder.load()

    /** The connection is [owner]'s from now on. */
    fun heldBy(owner: TcpOwnership) {
        holder.store(owner)
    }

    /** What this link counted so far, or [LinkStats.NotCounted] when no observer watches it. Any thread. */
    fun stats(): LinkStats =
        when (val counted = counted()) {
            LinkCounted.Off -> LinkStats.NotCounted
            is LinkCounted.On -> LinkStats.Counted(counted.bytesIn, counted.bytesOut, counted.reads, counted.writes)
        }
}
