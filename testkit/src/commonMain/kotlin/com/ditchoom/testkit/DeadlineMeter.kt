@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.testkit

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How much of each real-time deadline of the library a test used. A library limit (a 10 s handshake, a 15 s read, a 30 s stall) runs on
 * the clock its config holds; a test on the real clock that finishes at 9 s of a 10 s limit is green on a fast machine and red on a slow
 * one, and nothing in its source says so. [metered] wraps the real clock so that every deadline armed through `Clock.sleepUntil`
 * is measured by the clock itself: when the wait ends (its time passed, or the code that armed it was cancelled because the awaited
 * thing happened) the meter keeps the share of the deadline's length that had gone by. No sampling and no thread: a reading is taken only
 * where the library already arms or ends a wait, and only in a test, because only a test installs the wrapper.
 *
 * [assertWithin] fails a test whose deadline used more than [maxShare] and names each: its length, when it was armed, the share.
 * A deadline that ran out (share 1.0) is not a near miss, it is a limit the test waited for on the real clock (rule RT lists those), so
 * [assertWithin] reports it apart, and fails it only when [firedIsFailure] is set.
 *
 * What it cannot see: a deadline the library checks against `now()` without arming a wait, and kotlinx `withTimeout`, which counts
 * on the coroutine dispatcher's own clock. Deadlines shorter than [shortest] are not read: a 5 ms tick has no headroom to measure.
 *
 * ```
 * val meter = DeadlineMeter()
 * val config = TransportConfig.Default.metered(meter)
 * // ... the test, on the real clock ...
 * meter.assertWithin("MyTest.connects")
 * ```
 */
class DeadlineMeter(
    val maxShare: Double = DEFAULT_MAX_SHARE,
    val shortest: Duration = 1.seconds,
    val firedIsFailure: Boolean = false,
) {
    init {
        require(maxShare > 0.0 && maxShare < 1.0) { "maxShare $maxShare must be between 0 and 1, exclusive" }
    }

    /** One deadline's end: [length] it had, armed [armedAt] after the meter's first reading, [share] of the length gone, and whether it [fired]. */
    class Reading internal constructor(
        val length: Duration,
        val armedAt: Duration,
        val share: Double,
        val fired: Boolean,
    ) {
        override fun toString(): String =
            "a $length deadline armed ${armedAt.toString()} into the test " +
                (if (fired) "ran out (the test waited for it)" else "had ${percent(share)} used when it ended")
    }

    private val readings = AtomicReference<List<Reading>>(emptyList())
    private val first = AtomicReference<Long?>(null)

    /** What every deadline of at least [shortest] used, in the order they ended. */
    fun readings(): List<Reading> = readings.load()

    /** [real] with every wait it is asked for measured into this meter. */
    fun meter(real: Clock): Clock = MeteredClock(real, this)

    internal fun record(
        origin: Long,
        armed: Long,
        until: Long,
        ended: Long,
        fired: Boolean,
    ) {
        val length = (until - armed).nanoseconds
        if (length < shortest) return
        val share = if (fired) 1.0 else ((ended - armed).toDouble() / (until - armed).toDouble()).coerceIn(0.0, 1.0)
        val reading = Reading(length, (armed - origin).nanoseconds, share, fired)
        while (true) {
            val before = readings.load()
            if (readings.compareAndSet(before, before + reading)) return
        }
    }

    internal fun originAt(now: Long): Long {
        first.compareAndSet(null, now)
        return first.load() ?: now
    }

    /** The deadlines that used more than [maxShare] (and, when [firedIsFailure], those that ran out). */
    fun overShare(): List<Reading> = readings().filter { if (it.fired) firedIsFailure else it.share > maxShare }

    /** Fails with the test's name, each deadline's length and share, when one used more than [maxShare] of itself. */
    fun assertWithin(test: String) {
        val over = overShare()
        if (over.isEmpty()) return
        throw AssertionError(
            "$test depends on how fast the machine is: " +
                over.joinToString("; ") { it.toString() } +
                ". A deadline of the library that a test uses more than ${percent(maxShare)} of passes on a fast machine and fails on a slow one: " +
                "run the test on virtual time, or make what it waits for happen by an order the test forces.",
        )
    }

    companion object {
        /** The largest share of a real deadline a test may use. */
        const val DEFAULT_MAX_SHARE: Double = 0.5
    }
}

private fun percent(share: Double): String = "${(share * 1000).toInt() / 10.0}%"

/** [this] with every deadline armed on its monotonic clock measured by [meter]. */
fun Clocks.metered(meter: DeadlineMeter): Clocks = Clocks(meter.meter(monotonic), wall)

/** [this] on clocks that [meter] reads: for a test on the real clock, so the test fails when it used too much of a limit of the library. */
fun TransportConfig.metered(meter: DeadlineMeter): TransportConfig = withClocks(clocks.metered(meter))

private class MeteredClock(
    private val real: Clock,
    private val meter: DeadlineMeter,
) : Clock {
    override fun now(): Nanos = real.now()

    override suspend fun sleepUntil(time: Nanos) {
        val armed = real.now().raw
        val origin = meter.originAt(armed)
        try {
            real.sleepUntil(time)
        } catch (e: CancellationException) {
            meter.record(origin, armed, time.raw, real.now().raw, fired = false)
            throw e
        }
        meter.record(origin, armed, time.raw, real.now().raw, fired = true)
    }
}

/**
 * Runs [block] on [base] clocked by a fresh [DeadlineMeter] and fails with [test]'s name when a deadline of the library used more than
 * the meter's share of itself, after the block (also when it threw nothing). Use it for a test that runs on the real clock.
 */
suspend fun <T> withDeadlineMeter(
    test: String,
    base: TransportConfig = TransportConfig.Default,
    meter: DeadlineMeter = DeadlineMeter(),
    block: suspend (TransportConfig) -> T,
): T {
    val result = block(base.metered(meter))
    meter.assertWithin(test)
    return result
}
