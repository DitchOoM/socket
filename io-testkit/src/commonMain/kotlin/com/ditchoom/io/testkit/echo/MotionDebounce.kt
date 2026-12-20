package com.ditchoom.io.testkit.echo

import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.outcome.Value

/**
 * Turns a flapping motion classifier into a steady "is the device moving".
 *
 * Core Motion's activity classifier reports a moving phone as `moving`, `still`, `moving`, `still`
 * within seconds of each other while it drives: this morning's 4.4 h walk logged 445 moving and 445
 * still reports, 61% of the moving ones under 5 s and 90% of the still gaps under 3.5 s. Every report
 * was a log line and a reading for the pace to react to, though almost none of it was the device
 * stopping or starting.
 *
 * So a change of [moving] is accepted only once the classifier has held the other answer for
 * [toMoving] (to start) or [toStill] (to stop), judged at each [settle]. The defaults, 5 s and 5 s,
 * come from that walk: 5 s drops the 61% of moving blips and 5 s bridges more than nine in ten of
 * the still gaps, which leaves the walk's 445 moving episodes as 33 trips. The price is the same delay at a
 * real start, small against the pace's 2 minute motion hold.
 *
 * One writer (the classifier's callback and the 1 s tick are on the same thread in the app), readers
 * anywhere.
 */
public class MotionDebounce(
    private val toMoving: Duration = 5.seconds,
    private val toStill: Duration = 5.seconds,
) {
    /** What [settle] decided. */
    public sealed interface Step {
        public data object Same : Step

        /** The accepted answer changed to [moving]; [rawReports] raw reports were folded into this one decision since the last. */
        @Value
        public class Changed(
            val moving: Boolean,
            val rawReports: Int,
        ) : Step
    }

    /** The holds, for the run's `MOTION-DEBOUNCE` line. */
    public val line: String get() = "toMoving=${toMoving.inWholeSeconds}s toStill=${toStill.inWholeSeconds}s"

    @Volatile public var moving: Boolean = false
        private set

    private var raw: Boolean = false
    private var rawSince: Duration = Duration.ZERO
    private var reports: Int = 0

    /** The classifier said [nowMoving] at [at]. Only a change of its answer restarts the clock. */
    public fun report(
        nowMoving: Boolean,
        at: Duration,
    ) {
        reports++
        if (nowMoving != raw) {
            raw = nowMoving
            rawSince = at
        }
    }

    /** Judge the classifier's standing answer at [at]; call at least once a second. */
    public fun settle(at: Duration): Step {
        val held = at - rawSince
        val flips = raw != moving && held >= (if (raw) toMoving else toStill)
        if (!flips) return Step.Same
        moving = raw
        val folded = reports
        reports = 0
        return Step.Changed(moving, folded)
    }
}
