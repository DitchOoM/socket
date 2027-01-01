@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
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

/** The time that those who look at a loop from outside its thread are woken on: the process's, or a test's own. */
@InternalIoApi
class LookClock(
    val clock: Clock,
) {
    @InternalIoApi
    companion object {
        val Process: LookClock = LookClock(MonotonicClock)
    }
}

/** Milliseconds of this clock since 1970, for a caller that reads it often: the system's is read without an `Instant` where the platform can. */
@InternalIoApi
fun kotlin.time.Clock.epochMillis(): Long = if (this === kotlin.time.Clock.System) systemEpochMillis() else now().toEpochMilliseconds()

internal expect fun systemEpochMillis(): Long

/** The process's monotonic clock: what every socket transport's pump reads. */
@EngineApi
object MonotonicClock : TimerClock {
    private val origin = TimeSource.Monotonic.markNow()

    override fun now(): Nanos = Nanos(origin.elapsedNow().inWholeNanoseconds)

    override suspend fun sleepUntil(time: Nanos): Unit = delayUntil(time)

    override fun wakeAt(
        time: Nanos,
        on: CoroutineContext,
        wake: LaneWake,
    ): OneShot = droppableShot(time, on, wake)
}

/**
 * [Clock.sleepUntil] for a clock whose sleep is a `delay`. One can be over a moment early (its timer counts whole milliseconds, on a clock of
 * its own): then the rest is slept as well. A delay that leaves more than that ran on another time than this clock's, the virtual one of a
 * test: it is over when that says so, for sleeping again there would turn without a pause until this clock got to [time].
 */
internal suspend fun Clock.delayUntil(time: Nanos) {
    val wait = time.raw - now().raw
    if (wait > 0) delay(wait.nanoseconds)
    while (true) {
        val rest = time.raw - now().raw
        if (rest !in 1..EARLY_AT_MOST) return
        delay(rest.nanoseconds)
    }
}

/** How early a platform's timer can be: it counts whole milliseconds, and so may what it compares them with. */
private const val EARLY_AT_MOST = 2_000_000L

/** [Clock.wakeAt] for a clock whose sleep is a `delay`: a cancel ends the coroutine and its timer at once. */
@InternalIoApi
fun Clock.droppableShot(
    time: Nanos,
    on: CoroutineContext,
    wake: LaneWake,
): OneShot {
    // Not a child of whoever asks: a timer that is still kept must not hold its end.
    val sleeping =
        CoroutineScope(on.minusKey(Job)).launch {
            sleepUntil(time)
            wake.wake()
        }
    return OneShot { sleeping.cancel() }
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
