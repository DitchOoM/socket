@file:OptIn(ExperimentalAtomicApi::class, RawPoolApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.RawPoolApi
import com.ditchoom.socket.loop.DeadlineFired
import com.ditchoom.socket.loop.Rearmable
import com.ditchoom.socket.quic.core.conn.ConnWork
import com.ditchoom.socket.quic.core.conn.Inside
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.observe.Pool
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Whether the sweep's deadline is armed. */
private enum class SweepPhase { Idle, Armed }

/** The connection's deadline for the sweep: not made until the first buffer is kept. */
private sealed interface SweepClock {
    data object Unmade : SweepClock

    class Made(
        val deadline: Rearmable,
    ) : SweepClock
}

/**
 * Returns a connection's [stash] to the process [pool] once the connection has been quiet for [STASH_QUIET_NANOS]: a
 * connection that moves bytes keeps the buffers its streams trade, and one that stops holds none. The first buffer kept
 * hands this to the loop to arm its deadline; each time it falls due, buffers taken or kept since mean the connection is
 * not quiet yet, and it arms again. One cycle at a time, and none while nothing is kept.
 */
@Pool
internal class StashSweep(
    private val handToLoop: (ConnWork) -> Unit,
    private val stash: StreamStash,
    private val pool: BufferPool,
) : ConnWork(),
    DeadlineFired {
    /** Any thread: 1 while a cycle is queued, armed or running. */
    private val cycle = AtomicInt(0)

    /** Loop only. */
    private var clock: SweepClock = SweepClock.Unmade
    private var phase = SweepPhase.Idle

    /** Any thread: a buffer was kept. */
    fun stashed() {
        if (cycle.load() == 0 && cycle.compareAndSet(0, 1)) handToLoop(this)
    }

    override fun run(inside: Inside) {
        if (phase == SweepPhase.Idle) return arm(inside)
        phase = SweepPhase.Idle
        if (!stash.quiet()) return arm(inside)
        stash.slots.drain { pool.releaseRaw(it) }
        cycle.store(0)
        // A keep between the drain and the store saw a cycle running and started none.
        if (!stash.isEmpty() && cycle.compareAndSet(0, 1)) arm(inside)
    }

    private fun arm(inside: Inside) {
        val made =
            when (val now = clock) {
                is SweepClock.Made -> now
                is SweepClock.Unmade -> SweepClock.Made(inside.rearmable(this)).also { clock = it }
            }
        phase = SweepPhase.Armed
        inside.arm(made.deadline, inside.now() + STASH_QUIET_NANOS)
    }

    /** The loop: the deadline fell due; the sweep runs inside. */
    override fun fired(due: Long) = handToLoop(this)

    /** The connection ended before the sweep ran: what it keeps goes back at once. */
    override fun gone(end: ConnEnd) {
        stash.slots.drain { pool.releaseRaw(it) }
    }
}

/** How long a connection moves no buffer before the sweep returns its stash: long to a loop, short to a person. */
private const val STASH_QUIET_NANOS = 20_000_000L
