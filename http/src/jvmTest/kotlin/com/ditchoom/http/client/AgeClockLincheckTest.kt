@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.awaitCancellation
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Two calls that look at the time after the device slept an hour, over the real [AgeClock]: whatever the order, the hour is counted once.
 *
 * [CountsForEachModel] is the control: a look that adds the sleep before it says that it was seen. It must fail.
 */
internal abstract class AgeClockModel {
    private val monotonic = AtomicLong(1.seconds.inWholeNanoseconds)
    private val calendarMillis = AtomicLong(1_000_000)
    private val seen = ConcurrentLinkedQueue<Long>()

    private val clock =
        object : Clock {
            override fun now() = Nanos(monotonic.get())

            override suspend fun sleepUntil(time: Nanos) = awaitCancellation()
        }
    private val calendar =
        object : kotlin.time.Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(calendarMillis.get())
        }

    protected abstract fun ages(
        clock: Clock,
        calendar: kotlin.time.Clock,
    ): () -> Long

    private val now = ages(clock, calendar).also { sleepsAnHour() }

    private fun sleepsAnHour() {
        monotonic.addAndGet(1.seconds.inWholeNanoseconds)
        calendarMillis.addAndGet(1.hours.inWholeMilliseconds + 1.seconds.inWholeMilliseconds)
    }

    @Operation
    fun looks() = seen.add(now()).let { }

    @Validate
    fun theSleepIsCountedOnce() {
        val awake = 2.seconds.inWholeNanoseconds
        val rested = awake + 1.hours.inWholeNanoseconds
        check(now() == rested) { "the clock says ${now()} and not $rested" }
        check(seen.all { it == awake || it == rested }) { "seen: $seen" }
    }
}

internal class RealAgeClockModel : AgeClockModel() {
    override fun ages(
        clock: Clock,
        calendar: kotlin.time.Clock,
    ): () -> Long {
        val ages = AgeClock(clock, Calendar.Is(calendar))
        return { ages.now().raw }
    }
}

internal class CountsForEachModel : AgeClockModel() {
    override fun ages(
        clock: Clock,
        calendar: kotlin.time.Clock,
    ): () -> Long {
        fun ahead() = calendar.now().toEpochMilliseconds() * 1_000_000 - clock.now().raw
        val before = AtomicLong(ahead())
        val slept = AtomicLong()
        return {
            slept.addAndGet(ahead() - before.get())
            before.set(ahead())
            clock.now().raw + slept.get()
        }
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { repeat(2) { actor(AgeClockModel::looks) } }
                thread { repeat(2) { actor(AgeClockModel::looks) } }
            }
        }

class AgeClockLincheckTest {
    @Test
    fun aSleepIsCountedOnce() = options().check(RealAgeClockModel::class.java)
}

class CountsForEachLincheckTest {
    @Test
    fun aSleepCountedByEachIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(CountsForEachModel::class.java) }.let { }
    }
}
