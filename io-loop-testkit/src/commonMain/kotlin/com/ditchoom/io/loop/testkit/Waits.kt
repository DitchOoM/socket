package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.LoopTime
import com.ditchoom.io.loop.Nanos
import kotlin.test.fail
import kotlin.time.TimeSource

/** The monotonic clock the suites time with, as the loop's [Nanos]. */
object KitClock : LoopTime {
    private val origin = TimeSource.Monotonic.markNow()

    override fun now(): Nanos = Nanos(origin.elapsedNow().inWholeNanoseconds)
}

/** Polls [holds] until it is true, failing with [what] after [millis]. */
fun waitUntil(
    what: String,
    millis: Long = BOUND_MILLIS,
    holds: () -> Boolean,
) {
    val until = KitClock.now() + millis * NANOS_PER_MILLI
    while (!holds()) {
        if (KitClock.now() > until) fail("not within $millis ms: $what")
        pauseMillis(1)
    }
}

/** A rule the implementation's declared capabilities exclude: said loudly, never passed in silence. */
internal fun notVerified(
    suite: String,
    rule: String,
    needs: String,
) = println("NOT VERIFIED $suite.$rule: the implementation does not declare $needs")

/** How long a suite waits for something that should take microseconds before it calls it lost. */
const val BOUND_MILLIS = 5_000L
internal const val NANOS_PER_MILLI = 1_000_000L
