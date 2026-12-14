package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Confined
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.UdpSocketChannelFactory
import kotlin.time.ComparableTimeMark
import kotlin.time.TimeSource

/**
 * A connect's question of where its route leaves from, made when it asks for the setup lane: [probe] answers it, and
 * [monitor] says which network it is asked on. The monitor is resolved before the lane, as the process's is built off
 * the caller's thread on its first use: a setup that waited for it on the lane would rejoin the lane behind its herd.
 */
internal class RouteAsk(
    val monitor: NetworkMonitor,
    val probe: suspend (UdpSocketChannelFactory) -> RouteSource,
    /** The connect's time, on which asks and probes are ordered. */
    private val marks: TimeSource.WithComparableMarks,
) {
    val asked = marks.markNow()

    /** A probe of this ask's connect begins now. */
    fun probeBegins(): ComparableTimeMark = marks.markNow()
}

/**
 * The routes the setup lane probed, by peer, so a herd of connects to one peer probes once. A probe opens and binds a
 * socket on the one lane; where the system makes a bind slow (about 10 ms on WSL2's mirrored network) a herd of 1,024
 * that probes once each spends its deadlines in its probes, and its tail never sends.
 *
 * An answer serves an ask made before its probe began, through the same probe, while the ask's monitor reads the
 * network the probe read: it is newer than anything that connect knew when it asked. A later ask, a network that
 * changed, or another probe or monitor probes again. Only a resolved route is kept. Read and written on the lane only.
 */
@Confined
internal class RouteAnswers(
    private val kept: Int = ROUTE_ANSWERS_KEPT,
) {
    /** The last answer for each peer, least recently probed first. */
    private val answers = LinkedHashMap<PathKey, Answer>()

    /** Where the route to [peer] through [route] leaves from, for [ask]. */
    suspend fun routeFor(
        peer: PathKey,
        route: UdpSocketChannelFactory,
        ask: RouteAsk,
    ): RouteSource {
        val reading = MonitorReading(ask.monitor.state.value, ask.monitor.linkAddresses.value)
        when (val known = answers.getOrElse(peer) { Answer.None }) {
            is Answer.Probed -> if (known.serves(ask, reading)) return known.source
            is Answer.None -> Unit
        }
        val began = ask.probeBegins()
        val source = ask.probe(route)
        answers.remove(peer)
        when (source) {
            is RouteSource.Resolved -> {
                answers[peer] = Answer.Probed(began, ask, reading, source)
                if (answers.size > kept) answers.remove(answers.keys.first())
            }
            is RouteSource.PlatformAssigned, is RouteSource.Unresolved -> Unit
        }
        return source
    }

    /** A peer's last answer, or none kept. */
    private sealed interface Answer {
        data object None : Answer

        /** [by]'s probe answered [source] in a probe that began at [began], its monitor reading [reading]. */
        class Probed(
            private val began: ComparableTimeMark,
            private val by: RouteAsk,
            private val reading: MonitorReading,
            val source: RouteSource.Resolved,
        ) : Answer {
            fun serves(
                ask: RouteAsk,
                reading: MonitorReading,
            ): Boolean = ask.asked < began && ask.monitor === by.monitor && ask.probe === by.probe && reading == this.reading
        }
    }

    private companion object {
        /** The peers whose last answer is kept: a herd is to one peer, and a few herds run at once. */
        const val ROUTE_ANSWERS_KEPT = 16
    }
}

/** The route probe a connect makes unless a test names another: one instance, so the lane can tell two asks share it. */
internal val probeTheRoute: suspend (UdpSocketChannelFactory) -> RouteSource = { it.routeSourceAddress() }
