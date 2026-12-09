@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.trace.BlockedLoop
import com.ditchoom.socket.trace.Evidence
import com.ditchoom.socket.trace.FlightEvidence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** Whether something looks at a loop's running step from off its thread. */
private enum class Watch { Resting, Watching }

/** Whether a look at the running step is followed by another. */
internal enum class Look { Again, Last }

/**
 * Looks, from another thread and every [bound], at the step a loop's thread runs: a step that never returns can be named by
 * no other. It looks only while flight evidence is kept, which is the one thing that reads what it finds.
 */
@Published
internal class LoopStepWatch(
    private val bound: Duration,
    /** Starts the looking, off the loop's thread. */
    private val start: (LoopStepWatch) -> Unit,
    /** One look; the last once the loop stopped. */
    private val look: () -> Look,
) {
    private val watch = AtomicReference(Watch.Resting)

    /** The loop's thread, before it runs steps. Two reads at most once it watches, one while nothing is kept. */
    fun begin() {
        when (FlightEvidence.current()) {
            is Evidence.Off -> Unit
            is Evidence.Keeping ->
                if (watch.load() == Watch.Resting && watch.compareAndSet(Watch.Resting, Watch.Watching)) {
                    start(this)
                }
        }
    }

    /** Looks until the loop stopped, or no evidence is kept: its next step then begins another watch. */
    fun lookOnDefault() {
        CoroutineScope(Dispatchers.Default).launch { do delay(bound) while (looked() == Look.Again) }
    }

    private fun looked(): Look =
        when (FlightEvidence.current()) {
            is Evidence.Keeping -> look()
            is Evidence.Off -> {
                watch.store(Watch.Resting)
                Look.Last
            }
        }
}

/** What the pool that the loop named [loop] runs saw, kept as flight evidence: the steps that blocked that loop. */
internal fun keepBlocked(loop: String): (HandlerObservation) -> Unit =
    { seen ->
        when (seen) {
            is HandlerObservation.Stalled ->
                FlightEvidence.add(BlockedLoop(loop, seen.connection.value, described(seen.site), seen.heldNanos.nanoseconds))
            is HandlerObservation.Failed, is HandlerObservation.StepThrew, is HandlerObservation.AcceptFailed,
            is HandlerObservation.ThreadNotStarted,
            -> Unit
        }
    }
