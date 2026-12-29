@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * How far a listener is whose system tells its states on any thread, two at once also: its start ends once, and who hears of it hears that it
 * listens before that it ended.
 */
internal class ListenerPhase {
    private enum class Phase {
        /** It starts. */
        UnderWay,

        /** It listens, and that is being told. */
        Telling,

        /** It listens, and that was told. */
        Listening,

        /** It ended while it was being told that it listens: who tells that tells the end after it. */
        EndedInTelling,

        /** It never listened. */
        Refused,

        /** It listened, and its end is told. */
        Ended,
    }

    /** What the end of a listener is to who saw it. */
    enum class Ending {
        /** The start's end: it never listened. */
        Refusal,

        /** To be told now. */
        News,

        /** Told already, or somebody else's to tell. */
        Known,
    }

    private val phase = AtomicReference(Phase.UnderWay)

    /** Whether this ends the start: then the caller tells that it listens, and asks [endedInTelling] after. */
    fun listens(): Boolean = phase.compareAndSet(Phase.UnderWay, Phase.Telling)

    /** That it listens was told: whether it ended meanwhile, which is the caller's to tell now. */
    fun endedInTelling(): Boolean =
        !phase.compareAndSet(Phase.Telling, Phase.Listening) && phase.compareAndSet(Phase.EndedInTelling, Phase.Ended)

    /** Whether this ends the start: it does not listen. */
    fun refused(): Boolean = phase.compareAndSet(Phase.UnderWay, Phase.Refused)

    /** It failed or was cancelled. */
    fun ends(): Ending {
        while (true) {
            val (now, then, what) =
                when (val at = phase.load()) {
                    Phase.UnderWay -> Triple(at, Phase.Refused, Ending.Refusal)
                    Phase.Telling -> Triple(at, Phase.EndedInTelling, Ending.Known)
                    Phase.Listening -> Triple(at, Phase.Ended, Ending.News)
                    Phase.EndedInTelling, Phase.Refused, Phase.Ended -> return Ending.Known
                }
            if (phase.compareAndSet(now, then)) return what
        }
    }
}
