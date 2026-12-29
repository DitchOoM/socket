package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.core.path.sansio
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.transport.network.RoutePauses
import com.ditchoom.transport.network.SleeplessClock
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** Now, as the choice of routes is told it. */
internal fun FeedTimer.time(): com.ditchoom.sansio.Nanos = now().sansio()

/** The time the network feed reads, and its waits: the monotonic clock, or a test's virtual one. */
internal interface FeedTimer {
    fun now(): Nanos

    /** The time of a clock that runs on while the device sleeps and [now] may stand still; from an origin of its own. */
    fun sleepless(): Nanos

    /** Suspends until [at], a time of [now]'s. */
    suspend fun until(at: Nanos)

    /** [clock] and the coroutine's own delay. */
    class OnClock(
        private val clock: LoopClock,
    ) : FeedTimer {
        override fun now(): Nanos = clock.now()

        override fun sleepless(): Nanos = Nanos(SleeplessClock.now().raw)

        override suspend fun until(at: Nanos) = delay((at - now()).coerceAtLeast(0L).nanoseconds)
    }
}

/** The least time between two probes for the platform's news: a silent path is worth one, as quiche's own next one may be many seconds away. */
internal val NEWS_PROBE_APART = 2.seconds

/**
 * How a QUIC client paces its choice of routes: the way back from a standby link after 1 s, doubled to a minute, and to 5 min at first for a
 * route that did not hold for 10 min; a stop is short within 15 s, and a route works again once it carried for 15 s; a question for the
 * platform's words each 2 s at most.
 */
internal val QUIC_PAUSES =
    RoutePauses(
        firstReturn = 1.seconds,
        longestReturn = 1.minutes,
        longestFirstReturn = 5.minutes,
        holdDown = 10.minutes,
        shortStop = 15.seconds,
        held = 15.seconds,
        hintsApart = NEWS_PROBE_APART,
    )
