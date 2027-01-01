@file:OptIn(ExperimentalAtomicApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a loop was doing when it fell behind: the one definition every loop tells (the TCP loop, QUIC's loop, a datagram
 * host), so a stalled run reads the same wherever it stalled.
 */
@InternalIoApi
enum class LoopWaitedOn {
    /** A deadline the loop had armed ran after its time: the loop's thread was held, or not run, past it. */
    Deadline,

    /** One pass of the loop ran longer than the bound: every deadline and every socket behind it waited. */
    Pass,
}

/**
 * A loop ran [late] past what it promised, over [bound], measured on the loop's own clock: [loop] is the loop's name (its
 * thread's), [waitedOn] what it was doing, and [passes] how many passes it had made. Made only when a loop is late, never per
 * pass.
 */
@InternalIoApi
class LateLoop(
    val loop: String,
    val late: Duration,
    val bound: Duration,
    val waitedOn: LoopWaitedOn,
    val passes: Long,
) {
    override fun toString(): String = "loop $loop ran $late late (bound $bound) on a $waitedOn, after $passes passes"
}

/** A fact that tells one loop ran late: every layer's own fact for it implements this, so one reader sees them all. */
@InternalIoApi
interface LateLoopFact : Observed {
    /** How late the loop ran. */
    val late: Duration

    /** The bound it was judged by. */
    val bound: Duration

    /** What the loop was doing. */
    val waitedOn: LoopWaitedOn
}

/** Told, on the loop's thread, that a loop ran late. Must not throw and must not block. */
@InternalIoApi
fun interface LateLoopSink {
    fun late(report: LateLoop)

    /** Told, on a thread that is not the loop's, that a loop does not come back. Must not throw and must not block. */
    fun stuck(report: StuckLoop) = Unit

    @InternalIoApi
    companion object {
        /** Tells nothing. */
        val None: LateLoopSink = LateLoopSink { }
    }
}

/** A loop whose running pass any thread may measure, on the loop's own clock. */
@InternalIoApi
interface LoopGauge {
    /** The loop's name, which is its thread's. */
    val name: String

    /** Any thread: how long the pass in progress has run on the loop's clock; zero while the loop sleeps or between passes. */
    fun passRunningFor(): Duration

    /** Any thread: how many passes the loop has begun. */
    fun passes(): Long

    /** Any thread, for a failure report: the loop's last steps as text. */
    fun lastSteps(): String = ""
}

/** A gauge's place in [LateLoops], given up when its loop stops. */
@InternalIoApi
fun interface GaugeTicket {
    fun stopped()
}

/**
 * The shared definition of a late loop, and where loops report one. A loop measures itself against [BOUND] and reports a
 * late one here, once, when it happens; nothing is made or read per pass. Anything that wants to know (a test kit that takes
 * stacks) [listen]s; with none, a report is one atomic read. Every running loop is listed as a [LoopGauge], so a stall
 * that has not ended can be seen from another thread.
 */
@InternalIoApi
object LateLoops {
    /** A loop is late past this. */
    val BOUND: Duration = 1.seconds

    /** [BOUND] in nanoseconds. */
    const val BOUND_NANOS: Long = 1_000_000_000L

    private val listener = AtomicReference(LateLoopSink.None)
    private val gauges = AtomicReference<List<LoopGauge>>(emptyList())

    /** [LateLoop] for a deadline that ran [lateNanos] after its time on [loop], or null when that is within [boundNanos]. */
    fun deadlineRanLate(
        loop: String,
        lateNanos: Long,
        passes: Long,
        boundNanos: Long = BOUND_NANOS,
    ): LateLoop? =
        if (lateNanos > boundNanos) LateLoop(loop, lateNanos.nanoseconds, boundNanos.nanoseconds, LoopWaitedOn.Deadline, passes) else null

    /** [LateLoop] for a pass of [loop] that ran [ranNanos], or null when that is within [boundNanos]. */
    fun passRanLong(
        loop: String,
        ranNanos: Long,
        passes: Long,
        boundNanos: Long = BOUND_NANOS,
    ): LateLoop? =
        if (ranNanos >
            boundNanos
        ) {
            LateLoop(loop, ranNanos.nanoseconds, boundNanos.nanoseconds, LoopWaitedOn.Pass, passes)
        } else {
            null
        }

    /** Any thread: [report] reaches the listener, when there is one. */
    fun report(report: LateLoop) = listener.load().late(report)

    /** Any thread: [report] reaches the listener, when there is one. */
    fun report(report: StuckLoop) = listener.load().stuck(report)

    /** Any thread: [sink] is told every report from now on, in place of the one before; [LateLoopSink.None] stops it. Answers the one it replaces. */
    fun listen(sink: LateLoopSink): LateLoopSink = listener.exchange(sink)

    /** Any thread, when a loop starts: lists [gauge] until the ticket's [GaugeTicket.stopped]. */
    fun register(gauge: LoopGauge): GaugeTicket {
        while (true) {
            val seen = gauges.load()
            if (gauges.compareAndSet(seen, seen + gauge)) break
        }
        return GaugeTicket {
            while (true) {
                val seen = gauges.load()
                if (gauges.compareAndSet(seen, seen - gauge)) break
            }
        }
    }

    /** Every loop running now. */
    fun running(): List<LoopGauge> = gauges.load()
}
