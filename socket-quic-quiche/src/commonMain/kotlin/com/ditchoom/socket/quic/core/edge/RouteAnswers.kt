package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.NetworkMonitor
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.RouteSource
import com.ditchoom.socket.quic.UdpSocketChannelFactory
import com.ditchoom.socket.quic.core.observe.Confined
import kotlin.time.TimeSource

/**
 * The routes the setup lane probed, by peer, so a herd of connects to one peer probes once. A probe opens and binds a
 * socket on the one lane; where the system makes a bind slow (about 10 ms on WSL2's mirrored network) a herd of 1,024
 * that probes once each spends its deadlines in its probes, and its tail never sends.
 *
 * An answer serves a connect that asked for the lane before the probe began, while the connect's monitor reads the
 * network the probe read: it is newer than anything that connect knew when it asked. A connect that asked later, a
 * network that changed, or another probe or monitor probes again. Only a resolved route is kept. Read and written on
 * the lane only.
 */
@Confined
internal class RouteAnswers(
    private val kept: Int = ROUTE_ANSWERS_KEPT,
) {
    /** The last answer for each peer, least recently probed first. */
    private val answers = LinkedHashMap<PathKey, Answer>()

    /** Where the route to [peer] leaves from, for a connect that asked for the lane at [asked]. */
    suspend fun routeFor(
        peer: PathKey,
        route: UdpSocketChannelFactory,
        asked: TimeSource.Monotonic.ValueTimeMark,
        monitor: NetworkMonitor,
        probe: suspend (UdpSocketChannelFactory) -> RouteSource,
    ): RouteSource {
        val reading = MonitorReading(monitor.state.value, monitor.linkAddresses.value)
        when (val known = answers.getOrElse(peer) { Answer.None }) {
            is Answer.Probed -> if (known.serves(asked, monitor, reading, probe)) return known.source
            is Answer.None -> Unit
        }
        val began = TimeSource.Monotonic.markNow()
        val source = probe(route)
        answers.remove(peer)
        when (source) {
            is RouteSource.Resolved -> {
                answers[peer] = Answer.Probed(began, monitor, reading, probe, source)
                if (answers.size > kept) answers.remove(answers.keys.first())
            }
            is RouteSource.PlatformAssigned, is RouteSource.Unresolved -> Unit
        }
        return source
    }

    /** A peer's last answer, or none kept. */
    private sealed interface Answer {
        data object None : Answer

        /** [probe] answered [source] in a probe that began at [began], [monitor] reading [reading]. */
        class Probed(
            private val began: TimeSource.Monotonic.ValueTimeMark,
            private val monitor: NetworkMonitor,
            private val reading: MonitorReading,
            private val probe: suspend (UdpSocketChannelFactory) -> RouteSource,
            val source: RouteSource.Resolved,
        ) : Answer {
            fun serves(
                asked: TimeSource.Monotonic.ValueTimeMark,
                monitor: NetworkMonitor,
                reading: MonitorReading,
                probe: suspend (UdpSocketChannelFactory) -> RouteSource,
            ): Boolean = asked < began && monitor === this.monitor && probe === this.probe && reading == this.reading
        }
    }

    private companion object {
        /** The peers whose last answer is kept: a herd is to one peer, and a few herds run at once. */
        const val ROUTE_ANSWERS_KEPT = 16
    }
}
