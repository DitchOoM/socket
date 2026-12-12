@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.InternalIoApi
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
class LatenessCell {
    private val worst = AtomicLong(0L)
    private val latest = AtomicLong(0L)
    private val fires = AtomicLong(0L)
    private val passStarted = AtomicLong(0L)
    private val passes = AtomicLong(0L)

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
    }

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
