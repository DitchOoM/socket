@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.loop.DeadlineFired
import com.ditchoom.socket.loop.Rearmable
import com.ditchoom.socket.quic.core.conn.ConnWork
import com.ditchoom.socket.quic.core.conn.Inside
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.observe.Pool
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What a [MemoryHolder] found at a visit: it still holds memory, or it holds none and is no longer visited. */
internal enum class IdleVisit { Holding, Empty }

/**
 * Something on a connection's loop that holds stream memory between uses: a stream's read buffer, or its send chunk. It
 * keeps what it holds while it is busy, and gives it back when a visit finds it was not used since the one before.
 */
internal interface MemoryHolder {
    /** The loop, once each [IDLE_PERIOD_NANOS]: gives the memory back if it was idle since the last visit. */
    fun visit(): IdleVisit
}

/** Whether a holder is in the sweep's list: it asks to be put there once, while it holds memory. */
internal enum class Watching { No, Yes }

/** Whether bytes came since the sweep last looked: the one note a holder keeps of use. */
internal enum class Arrival { Quiet, Came }

/** Whether a sweep watches anything: one with no connection (a model's) watches nothing. */
private enum class SweepMode { Live, Off }

/** Whether the sweep's deadline is armed. */
private enum class SweepPhase { Off, Queued, Armed }

/** The connection's deadline for the sweep: not made until the first holder is watched. */
private sealed interface SweepClock {
    data object Unmade : SweepClock

    class Made(
        val deadline: Rearmable,
    ) : SweepClock
}

/**
 * Takes stream memory back from streams that went idle. A busy stream keeps its buffers, so a stream that moves bytes
 * takes none from the pool per message; the sweep visits every [watch]ed holder each [IDLE_PERIOD_NANOS] on the loop,
 * and a holder not used since the visit before gives its memory back: idle for between one period and two. Nothing
 * runs while no holder holds memory: the first one watched arms the deadline, and the visit that leaves none disarms it.
 * No timer per stream, and no per-message work beyond the holder's own plain note that it was used.
 *
 * The loop only: holders are watched and visited inside the connection.
 */
@Pool
internal class IdleSweep private constructor(
    private val handToLoop: (ConnWork) -> Unit,
    private val mode: SweepMode,
) : ConnWork(),
    DeadlineFired {
    constructor(handToLoop: (ConnWork) -> Unit) : this(handToLoop, SweepMode.Live)

    private val holders = ArrayList<MemoryHolder>()
    private var phase = SweepPhase.Off
    private var clock: SweepClock = SweepClock.Unmade

    /** The holders watched now, for a test's count. */
    fun watched(): Int = holders.size

    /** The loop: [holder] holds memory, and is visited until it holds none. */
    fun watch(holder: MemoryHolder) {
        if (mode == SweepMode.Off) return
        holders.add(holder)
        if (phase == SweepPhase.Off) {
            phase = SweepPhase.Queued
            handToLoop(this)
        }
    }

    override fun run(inside: Inside) {
        when (phase) {
            SweepPhase.Queued -> arm(inside)
            SweepPhase.Armed -> visit(inside)
            SweepPhase.Off -> Unit
        }
    }

    private fun visit(inside: Inside) {
        phase = SweepPhase.Off
        var kept = 0
        for (at in holders.indices) {
            val holder = holders[at]
            if (holder.visit() == IdleVisit.Holding) holders[kept++] = holder
        }
        while (holders.size > kept) holders.removeAt(holders.size - 1)
        if (kept > 0) arm(inside)
    }

    private fun arm(inside: Inside) {
        val made =
            when (val now = clock) {
                is SweepClock.Made -> now
                is SweepClock.Unmade -> SweepClock.Made(inside.rearmable(this)).also { clock = it }
            }
        phase = SweepPhase.Armed
        inside.arm(made.deadline, inside.now() + IDLE_PERIOD_NANOS)
    }

    /** The loop: the deadline fell due; the visit runs inside. */
    override fun fired(due: Long) {
        handToLoop(this)
    }

    /** The connection ended before the sweep ran: its holders give back what they hold as the end reaches them. */
    override fun gone(end: ConnEnd) = Unit

    companion object {
        /** A sweep that watches nothing: what a model's memory, and a pool with no connection, uses. */
        val Off = IdleSweep({ }, SweepMode.Off)
    }
}

/**
 * How often the sweep visits: a stream idle for this long, and not more than twice it, gives its memory back. Long to a
 * loop moving bytes, short to a person.
 */
internal const val IDLE_PERIOD_NANOS = 50_000_000L
