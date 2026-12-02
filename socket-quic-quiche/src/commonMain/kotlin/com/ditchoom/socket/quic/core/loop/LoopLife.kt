@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.observe.LoopCounts
import com.ditchoom.socket.quic.core.observe.LoopEnd
import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.core.udp.Thrown
import com.ditchoom.socket.testkit.trace.EndedLoop
import com.ditchoom.socket.testkit.trace.Evidence
import com.ditchoom.socket.testkit.trace.LoopTally
import com.ditchoom.socket.testkit.trace.FlightEvidence
import com.ditchoom.socket.testkit.trace.LoopStop
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** How a connection on a loop that stopped for this reason ends. */
internal fun LoopEnd.connEnd(): ConnEnd =
    when (this) {
        is LoopEnd.Closed -> ConnEnd.LoopStopped
        is LoopEnd.PassFailed -> ConnEnd.LoopFailed(Thrown(failure))
        is LoopEnd.ThreadRefused -> ConnEnd.LoopFailed(Thrown(failure))
    }

/** This end as the flight evidence records it. */
internal fun LoopEnd.recorded(): LoopStop =
    when (this) {
        is LoopEnd.Closed -> LoopStop.Closed
        is LoopEnd.PassFailed -> LoopStop.PassFailed(failure)
        is LoopEnd.ThreadRefused -> LoopStop.ThreadRefused(failure)
    }

/** Whether a loop runs, as any thread may read it. */
internal sealed interface LoopLife {
    data object Alive : LoopLife

    /** The loop stopped, for [end]. */
    class Stopped(
        val end: LoopEnd,
    ) : LoopLife
}

/** A loop's life, written once by the loop when it stops, and kept with the flight evidence then. */
@Published
internal class LoopLifeCell {
    private val state = AtomicReference<LoopLife>(LoopLife.Alive)

    fun load(): LoopLife = state.load()

    /** The loop named [loop] stopped, for [end], having counted [counts] and recorded [flight]; on the loop's thread. */
    fun stopped(
        loop: String,
        end: LoopEnd,
        counts: LoopCounts,
        flight: LoopFlight,
    ) {
        state.store(LoopLife.Stopped(end))
        when (FlightEvidence.current()) {
            is Evidence.Off -> Unit
            is Evidence.Keeping -> FlightEvidence.add(EndedLoop(loop, end.recorded(), LoopTally(0, 0, 0, 0, 0, 0, 0), emptyList()))
        }
    }
}

/** Where a loop's own thread stands: running, closing at the end of this pass, or stopped. */
internal sealed interface Run {
    data object Running : Run

    class Closing(
        val then: Runnable,
    ) : Run

    /** The stop began: what it releases is never released again, and the loop never runs another pass. */
    data object Stopped : Run
}
