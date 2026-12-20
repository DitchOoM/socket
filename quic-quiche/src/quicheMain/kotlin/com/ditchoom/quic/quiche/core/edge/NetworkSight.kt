package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.Published
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkObservation
import com.ditchoom.quic.NetworkAtClose
import com.ditchoom.quic.quiche.core.time.LoopClock
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.nanoseconds

/**
 * What a connection sees of its network, read once, as it ends ([atEnd]): nothing, or the monitor's last observation and
 * how long its state had held.
 */
internal sealed interface NetworkSight {
    /** No monitor watches this connection: a server's, or one on a monitor that never changes. */
    data object Unobserved : NetworkSight

    /**
     * The monitor's last observation, written by the one collector [watchForEnd] starts; until it emits, the state the
     * connect read, [NetworkObservation.Unsequenced]. An observation whose state equals the last one's keeps the time
     * that state began: it is density, not a change. Times are read on [clock], the connection's loop clock.
     */
    @Published
    class Watched(
        first: NetworkObservation,
        private val clock: LoopClock,
    ) : NetworkSight {
        private val last = MutableStateFlow(Sight(first, clock.now()))

        /** The collector's only: [observation] is the monitor's latest. */
        fun observed(observation: NetworkObservation) {
            val was = last.value
            val since = if (was.observation.state == observation.state) was.since else clock.now()
            last.value = Sight(observation, since)
        }

        /**
         * Suspends until the collector has taken an observation that [seen] accepts, as the last one or any later: the
         * event for a caller that needs the sight to have caught up with its monitor, where a wait by the clock or a
         * count of yields is no proof. Each observation is a new value, so none is merged into the one before it.
         */
        suspend fun awaitObserved(seen: (NetworkObservation) -> Boolean) {
            last.first { seen(it.observation) }
        }

        fun now(): NetworkAtClose {
            val now = last.value
            return NetworkAtClose.Observed(now.observation, (clock.now() - now.since).nanoseconds)
        }
    }
}

/** The network at this moment, as the end freezes it. */
internal fun NetworkSight.atEnd(): NetworkAtClose =
    when (this) {
        is NetworkSight.Unobserved -> NetworkAtClose.NotObserved
        is NetworkSight.Watched -> now()
    }

/** One observation and when its state began. */
private class Sight(
    val observation: NetworkObservation,
    val since: Nanos,
)

/** What a client on [monitor] sees: nothing on [NetworkMonitor.AlwaysAvailable], which never changes; its state otherwise. */
internal fun sightOf(
    monitor: NetworkMonitor,
    clock: LoopClock,
): NetworkSight =
    if (monitor === NetworkMonitor.AlwaysAvailable) {
        NetworkSight.Unobserved
    } else {
        NetworkSight.Watched(NetworkObservation.Unsequenced(monitor.state.value), clock)
    }

/** Collects [monitor]'s observations into [sight] on [context] while this scope runs; nothing for an unobserved one. */
internal fun CoroutineScope.watchForEnd(
    monitor: NetworkMonitor,
    sight: NetworkSight,
    context: CoroutineContext = setupLane,
) {
    when (sight) {
        is NetworkSight.Unobserved -> Unit
        is NetworkSight.Watched ->
            launch(context + CoroutineName("quic-core/network-sight")) { monitor.observations.collect(sight::observed) }
    }
}
