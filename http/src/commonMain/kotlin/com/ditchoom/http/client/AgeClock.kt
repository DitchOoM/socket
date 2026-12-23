@file:OptIn(ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.io.epochMillis
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.after
import kotlin.concurrent.atomics.AtomicLong
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** The calendar beside a client's clock, when what it dials with has one. */
internal sealed interface Calendar {
    /** Only a monotonic clock is known: time asleep is not seen. */
    object None : Calendar

    class Is(
        val clock: kotlin.time.Clock,
    ) : Calendar
}

/**
 * How old a pooled connection is, and how long it has been idle: the client's [clock], and the time the device slept on top. The monotonic
 * clock of most systems stands still while the device sleeps, the server's does not: a connection idle since before the sleep would look
 * young, and the server closed it long ago.
 *
 * The sleep is what the [calendar] moved more than the clock. A calendar is also set by hand or by the network, so it can only ever make a
 * connection look older, never younger: set forward, idle connections are retired early (a handshake each); set back, or set back while the
 * device slept, the clock alone counts, as without a calendar. Nothing in use is ended by it.
 *
 * It looks at the calendar once every [LOOK]: a device does not fall asleep and wake again within that, and calls back to back cost nothing.
 */
internal class AgeClock(
    private val clock: Clock,
    private val calendar: Calendar,
) {
    // The last look at the calendar: when it was, by how much the calendar was ahead of the clock then, and what the device slept until
    // then. Three words and no object, so that a look allocates nothing: whoever moves [ahead] on is the one that adds the step to [slept].
    private val looked: AtomicLong
    private val ahead: AtomicLong
    private val slept = AtomicLong(0)

    init {
        val at = clock.now().raw
        looked = AtomicLong(at)
        ahead = AtomicLong(aheadAt(at))
    }

    private fun aheadAt(at: Long): Long = if (calendar is Calendar.Is) calendar.clock.epochMillis() * NANOS_PER_MILLI - at else 0

    /** Never goes back. */
    fun now(): Nanos {
        val at = clock.now().raw
        if (calendar is Calendar.Is && at - looked.load() >= LOOK) look(at)
        return Nanos(at + slept.load())
    }

    private fun look(at: Long) {
        looked.store(at)
        while (true) {
            val before = ahead.load()
            val now = aheadAt(at)
            val moved = now - before
            // The two clocks drift, and one is coarse: less than a step is no sleep, and kept as it was, so that a slow drift is not lost.
            if (moved > -STEP && moved < STEP) return
            if (!ahead.compareAndSet(before, now)) continue
            if (moved > 0) slept.fetchAndAdd(minOf(moved, MOST)).let { }
            return
        }
    }

    /** Returns once [now] has reached [time], or later by what the device sleeps meanwhile. */
    suspend fun sleepUntil(time: Nanos) = clock.sleepUntil(clock.now().after((time.raw - now().raw).coerceAtLeast(0).nanoseconds))

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
        val LOOK = 10.milliseconds.inWholeNanoseconds
        val STEP = 1.seconds.inWholeNanoseconds

        /** What one step counts at most: a calendar that starts in 1970 and is then set is no sleep of fifty years. */
        val MOST = 30.days.inWholeNanoseconds
    }
}
