@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.delay
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TimeSource

/**
 * The two clocks library logic reads: [monotonic] for every wait, deadline and age, and [wall] for what the calendar
 * decides (a certificate's validity, a token's expiry). Nothing else in a production source reads time; this file is
 * the one place that names the system's clocks (`CoreDefaultsCheck` rule T), and a component is handed its clocks by its
 * configuration or its parent. [System] is what every default holds, so a user writes nothing; a simulation holds its own.
 */
@InternalIoApi
class Clocks(
    val monotonic: Clock,
    val wall: kotlin.time.Clock,
) {
    /** [monotonic] as a `TimeSource`: marks for the code that measures an age or what is left of a bound. */
    val marks: TimeSource.WithComparableMarks = monotonic.asTimeSource()

    companion object {
        /** The process's clocks. */
        val System: Clocks = Clocks(MonotonicClock, kotlin.time.Clock.System)
    }
}

/** The process's monotonic clock: what every socket transport's pump reads. */
@InternalIoApi
object MonotonicClock : Clock {
    private val origin = TimeSource.Monotonic.markNow()

    override fun now(): Nanos = Nanos(origin.elapsedNow().inWholeNanoseconds)

    override suspend fun sleepUntil(time: Nanos) {
        val wait = time.raw - now().raw
        if (wait > 0) delay(wait.nanoseconds)
    }
}

/** This clock as a `TimeSource`: marks for the code that measures an age or what is left of a bound. */
@InternalIoApi
fun Clock.asTimeSource(): TimeSource.WithComparableMarks = ClockTimeSource(this)

/** A `TimeSource` that reads [clock]: a mark is a reading, and its elapsed time is what [clock] has moved since. */
private class ClockTimeSource(
    private val clock: Clock,
) : TimeSource.WithComparableMarks {
    override fun markNow(): ComparableTimeMark = ClockMark(clock, clock.now().raw)
}

private class ClockMark(
    private val clock: Clock,
    private val at: Long,
) : ComparableTimeMark {
    override fun elapsedNow(): Duration = (clock.now().raw - at).nanoseconds

    override fun plus(duration: Duration): ComparableTimeMark =
        ClockMark(clock, if (duration.isInfinite()) Long.MAX_VALUE else at + duration.inWholeNanoseconds)

    override fun minus(other: ComparableTimeMark): Duration {
        require(other is ClockMark && other.clock === clock) { "marks of different clocks cannot be compared" }
        return (at - other.at).nanoseconds
    }

    override fun equals(other: Any?): Boolean = other is ClockMark && other.clock === clock && other.at == at

    override fun hashCode(): Int = at.hashCode()
}
