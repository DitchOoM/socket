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
 * A deadline that ran out is not a near miss, it is a limit the test waited for on the real clock (rule RT lists those), so it is a
 * [RanOut] of its own, failed only by [assertNoneRanOut].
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
    maxShare: Double = DEFAULT_MAX_SHARE,
    val shortest: Duration = 1.seconds,
) {
    /** The largest share a deadline may use, held between 1% and 99%: a share of 0 or 1 would flag every deadline or none. */
    val maxShare: Double = maxShare.coerceIn(0.01, 0.99)

    /** A deadline of [length] armed [armedAt] after the clock was wrapped, whose waiter was cancelled because the awaited thing happened, with [share] of [length] gone. */
    class Cancelled internal constructor(
        val length: Duration,
        val armedAt: Duration,
        val share: Double,
    ) {
        override fun toString(): String = "a $length deadline armed $armedAt into the test had ${percent(share)} used when it ended"
    }

    /** A deadline of [length] armed [armedAt] after the clock was wrapped that nothing ended before its time: the test waited for the limit itself on the real clock (rule RT lists those). */
    class RanOut internal constructor(
        val length: Duration,
        val armedAt: Duration,
    ) {
        override fun toString(): String = "a $length deadline armed $armedAt into the test ran out (the test waited for it)"
    }

    private val cancelled = AtomicReference<List<Cancelled>>(emptyList())
    private val ranOutAll = AtomicReference<List<RanOut>>(emptyList())

    /** Every deadline of at least [shortest] whose waiter was cancelled, in the order they ended. */
    fun cancelled(): List<Cancelled> = cancelled.load()

    /** [real] with every wait it is asked for measured into this meter. */
    fun meter(real: Clock): Clock = MeteredClock(real, this, real.now().raw)

    internal fun record(
        origin: Long,
        armed: Long,
        until: Long,
        ended: Long,
        ranOut: Boolean,
    ) {
        val length = (until - armed).nanoseconds
        if (length < shortest) return
        val armedAt = (armed - origin).nanoseconds
        if (ranOut) {
            val reading = RanOut(length, armedAt)
            while (true) {
                val before = ranOutAll.load()
                if (ranOutAll.compareAndSet(before, before + reading)) return
            }
        }
        val reading = Cancelled(length, armedAt, ((ended - armed).toDouble() / (until - armed).toDouble()).coerceIn(0.0, 1.0))
        while (true) {
            val before = cancelled.load()
            if (cancelled.compareAndSet(before, before + reading)) return
        }
    }

    /** The deadlines that used more than [maxShare] of themselves when they ended. */
    fun overShare(): List<Cancelled> = cancelled().filter { it.share > maxShare }

    /** The deadlines that nothing ended before their time. */
    fun ranOut(): List<RanOut> = ranOutAll.load()

    /** Fails with the test's name, each deadline's length and share, when one used more than [maxShare] of itself. */
    fun assertWithin(test: String) {
        val over = overShare()
        if (over.isEmpty()) return
        throw AssertionError(
            "$test depends on how fast the machine is: " +
                over.joinToString("; ") { it.toString() } +
                ". A deadline of the library that a test uses more than ${percent(
                    maxShare,
                )} of passes on a fast machine and fails on a slow one: " +
                "run the test on virtual time, or make what it waits for happen by an order the test forces.",
        )
    }

    /** Fails when a deadline ran out: for a test that is not meant to wait for a limit on the real clock. */
    fun assertNoneRanOut(test: String) {
        val out = ranOut()
        if (out.isEmpty()) return
        throw AssertionError("$test waited for a limit of the library on the real clock: " + out.joinToString("; ") { it.toString() })
    }

    companion object {
        /** The largest share of a real deadline a test may use. */
        const val DEFAULT_MAX_SHARE: Double = 0.5
    }
}

/** [share] as a percentage with one decimal, built from whole tenths so that every platform prints the same text ("60.0%", never "60"). */
internal fun percent(share: Double): String {
    val tenths = (share * 1000).toInt()
    return "${tenths / 10}.${tenths % 10}%"
}

/** [this] with every deadline armed on its monotonic clock measured by [meter]. */
fun Clocks.metered(meter: DeadlineMeter): Clocks = Clocks(meter.meter(monotonic), wall)

/** [this] on clocks that [meter] reads: for a test on the real clock, so the test fails when it used too much of a limit of the library. */
fun TransportConfig.metered(meter: DeadlineMeter): TransportConfig = withClocks(clocks.metered(meter))

private class MeteredClock(
    private val real: Clock,
    private val meter: DeadlineMeter,
    private val origin: Long,
) : Clock {
    override fun now(): Nanos = real.now()

    override suspend fun sleepUntil(time: Nanos) {
        val armed = real.now().raw
        try {
            real.sleepUntil(time)
        } catch (e: CancellationException) {
            meter.record(origin, armed, time.raw, real.now().raw, ranOut = false)
            throw e
        }
        meter.record(origin, armed, time.raw, real.now().raw, ranOut = true)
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
