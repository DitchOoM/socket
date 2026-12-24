@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Published
import com.ditchoom.io.loop.SingleOwner
import com.ditchoom.io.loop.Span
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Where the process stands with its claims of a radio for answers that were only late. */
@SingleOwner(owner = "edge/ClaimPace.kt")
private sealed interface Pace {
    /** The last claim carried a connection, or none was made: the next may be made at once. */
    data object Free : Pace

    /** A claim given back at [since] had carried nothing: none for a late answer before [until], [gap] later. */
    class Paused(
        val since: Nanos,
        val until: Nanos,
        val gap: Span,
    ) : Pace
}

/** Whether a radio may be claimed for an answer that is only late. */
internal enum class LateClaim { Allowed, Paused }

/**
 * How often this process turns a radio on for an answer that is only late: a claim that carried nothing before it was
 * given back was needless, and the next one waits [FIRST_PAUSE], doubled for each needless one after it up to
 * [LONGEST_PAUSE]; one that carried starts it over. A path that is silent asks whatever this says. One for all
 * connections of the process, as they share the radio; read and written on any of their feeds.
 */
@Published
internal class ClaimPace {
    private val now = AtomicReference<Pace>(Pace.Free)

    fun lateClaim(at: Nanos): LateClaim =
        when (val p = now.load()) {
            is Pace.Free -> LateClaim.Allowed
            is Pace.Paused -> if (at < p.until) LateClaim.Paused else LateClaim.Allowed
        }

    /** The claim made at [claimed] is given back at [at] and carried nothing. One made before the pause that stands began it with others: it counts once. */
    fun needless(
        claimed: Nanos,
        at: Nanos,
    ) {
        while (true) {
            val was = now.load()
            val gap =
                when (was) {
                    is Pace.Free -> FIRST_PAUSE
                    is Pace.Paused -> if (claimed < was.since) return else Span(minOf(was.gap.nanos * 2, LONGEST_PAUSE.nanos))
                }
            if (now.compareAndSet(was, Pace.Paused(at, at + gap.nanos, gap))) return
        }
    }

    /** A claimed radio carried a connection. */
    fun carried() = now.store(Pace.Free)

    companion object {
        val FIRST_PAUSE = Span(60_000_000_000L)
        val LONGEST_PAUSE = Span(1_800_000_000_000L)
    }
}
