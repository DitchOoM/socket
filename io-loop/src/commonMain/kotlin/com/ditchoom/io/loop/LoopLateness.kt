@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoopSink
import com.ditchoom.io.LateLoops
import com.ditchoom.io.LoopGauge
import com.ditchoom.io.LoopWaitedOn
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Raw facts about how late a loop runs what it promised, readable from any thread, with no thresholds (the shape of
 * Tokio's `RuntimeMetrics`): [worst] and [latest] are how long after their due time deadlines ran, [lateFires] how many
 * ran after it, and [passRunningFor] how long the pass in progress has run (zero while the loop sleeps or between
 * passes), so a stall that has not ended yet is visible.
 *
 * A deadline is measured against the reading its pass began with, so one that fires later in a pass, after an early
 * long action, is stamped with the pass's start and its lateness is understated; [passRunningFor] covers that.
 */
@InternalIoApi
class LoopLateness(
    val worst: Duration,
    val latest: Duration,
    val lateFires: Long,
    val passRunningFor: Duration,
)

/**
 * The cell a loop publishes [LoopLateness] through. The loop thread is the only writer; any thread reads without a
 * lock. Writes go in the order worst, latest, count and a read goes the other way, so a reader never sees a [latest]
 * larger than the [worst] it sees. A pass is running while [passes] is odd: the loop writes the start time once per
 * pass, from the clock reading it already made, then makes the count odd; it makes it even when the pass ends. The
 * count, not the times, says whether a pass runs, so two passes that read the same time (a virtual clock that has not
 * moved) are told apart.
 */
@InternalIoApi
class LatenessCell(
    /** The loop's name, which a late report carries. */
    private val loop: String = "",
    /** Told, on the loop, the first deadline of a pass that runs over [boundNanos] late; [LateLoops] is told too. */
    private val sink: LateLoopSink = LateLoopSink.None,
    private val boundNanos: Long = LateLoops.BOUND_NANOS,
) {
    private val worst = AtomicLong(0L)
    private val latest = AtomicLong(0L)
    private val fires = AtomicLong(0L)
    private val passStarted = AtomicLong(0L)
    private val passes = AtomicLong(0L)

    /** The pass a late report was last made in: a stall that ran a million deadlines late is one report. */
    private var reportedIn = -1L

    /** Loop thread: a deadline due at [dueNanos] runs at [nowNanos], the reading the fire path already has. */
    fun fired(
        nowNanos: Long,
        dueNanos: Long,
    ) {
        val late = nowNanos - dueNanos
        if (late <= 0L) return
        if (late > worst.load()) worst.store(late)
        latest.store(late)
        fires.store(fires.load() + 1)
        if (late > boundNanos) tellLate(late)
    }

    private fun tellLate(late: Long) {
        val pass = passes.load()
        if (reportedIn == pass) return
        reportedIn = pass
        val report = LateLoop(loop, late.nanoseconds, boundNanos.nanoseconds, LoopWaitedOn.Deadline, (pass + 1) / 2)
        try {
            LateLoops.report(report)
            sink.late(report)
        } catch (failure: Throwable) {
            // A listener or a seat that throws is reported on this thread; it never stops the loop's deadlines.
            reportOnThisThread(failure)
        }
    }

    /** Any thread: how many passes the loop has begun. */
    fun passesBegun(): Long = (passes.load() + 1) / 2

    /** Any thread: whether a pass runs. */
    val isRunning: Boolean get() = passes.load() % 2 == 1L

    /** Loop thread: a pass begins at [nowNanos]. */
    fun passBegan(nowNanos: Long) {
        passStarted.store(nowNanos)
        val count = passes.load()
        if (count % 2 == 0L) passes.store(count + 1)
    }

    /** Loop thread: the pass that began last has ended, or the loop goes to sleep. */
    fun passEnded() {
        val count = passes.load()
        if (count % 2 == 1L) passes.store(count + 1)
    }

    /** Any thread: what the loop shows at [now]. */
    fun read(now: Nanos): LoopLateness = read(now, ReadOrder.AgainstTheWrites)

    /** [read], with a [ReadOrder] a model-checked control can break. */
    internal fun read(
        now: Nanos,
        order: ReadOrder,
    ): LoopLateness {
        val running = passes.load() % 2 == 1L
        val started = passStarted.load()
        val count: Long
        val l: Long
        val w: Long
        when (order) {
            ReadOrder.AgainstTheWrites -> {
                count = fires.load()
                l = latest.load()
                w = worst.load()
            }
            ReadOrder.WithTheWrites -> {
                w = worst.load()
                l = latest.load()
                count = fires.load()
            }
        }
        val runningFor = if (running) maxOf(0L, now.value - started) else 0L
        return LoopLateness(w.nanoseconds, l.nanoseconds, count, runningFor.nanoseconds)
    }
}

/** The order a reader takes the cell's words in: against the order the loop writes them (right), or with it (a control that must fail). */
internal enum class ReadOrder { AgainstTheWrites, WithTheWrites }

/** A loop's running pass, as [LateLoops] lists it: read from any thread through the loop's [port], on the loop's own [time]. */
@InternalIoApi
class PortGauge(
    override val name: String,
    private val port: LoopPort<*, *>,
    private val time: LoopTime,
) : LoopGauge {
    override fun passRunningFor(): Duration = port.lateness(time.now()).passRunningFor

    override fun passes(): Long = port.passesBegun()

    override fun lastSteps(): String = port.lastSteps()
}
