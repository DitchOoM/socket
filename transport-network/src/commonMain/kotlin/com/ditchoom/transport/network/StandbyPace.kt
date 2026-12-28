@file:OptIn(ExperimentalAtomicApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.after
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** Whether a radio may be claimed for an answer that is only late. */
internal enum class LateClaim { Allowed, Paused }

/**
 * How often this process turns a radio on for an answer that is only late: a claim that carried nothing before it was
 * given back was needless, and the next one waits a minute, doubled for each needless one after it up to 30 minutes; one
 * that carried starts it over. A path that is silent asks whatever this says. One for all protocols and connections of the
 * process, as they share the radio; read and written on any thread. [standbySourceOfThisDevice] has the process's own;
 * one is made only for a [StandbySource] of a test.
 */
@EngineApi
class StandbyPace {
    /** Where the process stands with its claims of a radio for answers that were only late. */
    private sealed interface Pace {
        /** The last claim carried a connection, or none was made: the next may be made at once. */
        data object Free : Pace

        /** A claim given back at [since] had carried nothing: none for a late answer before [until], [gap] later. */
        class Paused(
            val since: Nanos,
            val until: Nanos,
            val gap: Duration,
        ) : Pace
    }

    private val now = AtomicReference<Pace>(Pace.Free)

    internal fun lateClaim(at: Nanos): LateClaim =
        when (val p = now.load()) {
            is Pace.Free -> LateClaim.Allowed
            is Pace.Paused -> if (at.raw < p.until.raw) LateClaim.Paused else LateClaim.Allowed
        }

    /** The claim made at [claimed] is given back at [at] and carried nothing. One made before the pause that stands began it with others: it counts once. */
    internal fun needless(
        claimed: Nanos,
        at: Nanos,
    ) {
        while (true) {
            val was = now.load()
            val gap =
                when (was) {
                    is Pace.Free -> FIRST_PAUSE
                    is Pace.Paused -> if (claimed.raw < was.since.raw) return else minOf(was.gap * 2, LONGEST_PAUSE)
                }
            if (now.compareAndSet(was, Pace.Paused(at, at.after(gap), gap))) return
        }
    }

    /** A claimed radio carried a connection. */
    internal fun carried() = now.store(Pace.Free)

    private companion object {
        val FIRST_PAUSE = 1.minutes
        val LONGEST_PAUSE = 30.minutes
    }
}
