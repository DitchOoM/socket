package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.quic.core.observe.Confined
import com.ditchoom.socket.quic.core.sched.HostKernel
import com.ditchoom.socket.quic.core.sched.kernelOfThisRuntime

/** A slot offered to [LoopChoice], with the connections its loop holds. */
private sealed interface Pick {
    data object None : Pick

    class At(
        val index: Int,
        val connections: Long,
    ) : Pick
}

/** How a [LoopSet] places connections on its loops. */
internal sealed interface LoopPlacing {
    /**
     * The densest loop holding fewer than [cap] connections and not busy for [busyPermille] of its time, then a fresh
     * loop: see [LoopChoice]. The cap keeps one loop's core from becoming every connection's ceiling, since a
     * connection never moves once placed.
     */
    class Dense(
        val cap: Long = DENSE_CAP,
        val busyPermille: Int = LoopChoice.BUSY_PERMILLE,
    ) : LoopPlacing

    /** The loop with the fewest connections, a slot not started counting none; of equals, the first. */
    data object Spread : LoopPlacing

    companion object {
        /**
         * Connections one loop takes before the next opens, where placement is dense. Measured on Studio, 64 connections
         * over 4 loops: a cap of 8 or 16 spreads them as thinly as [Spread] (140 MiB/s, 60 ms CPU per MiB uploading),
         * 32 halves that cost, and 64 matches no cap (548 MiB/s, 6 ms).
         */
        const val DENSE_CAP = 64L
    }
}

/**
 * Placement for sockets on [kernel]. Darwin's wakes, receives and sends cost so much per call that loops lightly loaded
 * with spread connections cost several times the CPU per byte of dense ones (Studio, 64 connections on 4 loops: 59
 * against 5 ms per MiB); Linux batches in the kernel (GRO, GSO), where spreading buys cores and costs nothing per byte.
 */
internal fun placingOf(kernel: HostKernel): LoopPlacing =
    when (kernel) {
        HostKernel.Darwin -> LoopPlacing.Dense()
        HostKernel.Linux, HostKernel.Windows, HostKernel.Other -> LoopPlacing.Spread
    }

/** This runtime's [LoopPlacing], chosen once per process. */
internal val placingOfThisRuntime: LoopPlacing = placingOf(kernelOfThisRuntime)

/**
 * Which of a set's loops takes the next connection, offered each slot in turn: the alive loop with the most connections
 * that is neither busy nor full keeps load dense, since a loop serving many connections reads, sends and wakes for them
 * together; with each started loop busy or full, a loop not started yet; with every loop started, the one with the fewest.
 */
@Confined
internal class LoopChoice(
    private val placing: LoopPlacing,
) {
    private val busyPermille =
        when (placing) {
            is LoopPlacing.Dense -> placing.busyPermille
            is LoopPlacing.Spread -> 0
        }
    private val cap =
        when (placing) {
            is LoopPlacing.Dense -> placing.cap
            is LoopPlacing.Spread -> 0L
        }

    private var densest: Pick = Pick.None
    private var fewest: Pick = Pick.None
    private var unstarted: Pick = Pick.None

    /** The fewest over every slot offered, a slot not started counting none: what [LoopPlacing.Spread] takes. */
    private var fewestOfAll: Pick = Pick.None

    fun unstarted(index: Int) {
        if (unstarted === Pick.None) unstarted = Pick.At(index, 0L)
        if (fewerPicked(fewestOfAll, 0L)) fewestOfAll = Pick.At(index, 0L)
    }

    fun running(
        index: Int,
        connections: Long,
        busy: Int,
    ) {
        if (busy < busyPermille && connections < cap && morePicked(densest, connections)) densest = Pick.At(index, connections)
        if (fewerPicked(fewest, connections)) fewest = Pick.At(index, connections)
        if (fewerPicked(fewestOfAll, connections)) fewestOfAll = Pick.At(index, connections)
    }

    /** The slot chosen; offered no slot at all, the first. */
    fun chosen(): Int {
        val order =
            when (placing) {
                is LoopPlacing.Dense -> arrayOf(densest, unstarted, fewest)
                is LoopPlacing.Spread -> arrayOf(fewestOfAll)
            }
        for (pick in order) if (pick is Pick.At) return pick.index
        return 0
    }

    private fun morePicked(
        pick: Pick,
        connections: Long,
    ) = when (pick) {
        is Pick.None -> true
        is Pick.At -> connections > pick.connections
    }

    private fun fewerPicked(
        pick: Pick,
        connections: Long,
    ) = when (pick) {
        is Pick.None -> true
        is Pick.At -> connections < pick.connections
    }

    companion object {
        /** A loop busy for this share of its time, per mille, takes no more connections while another can. */
        const val BUSY_PERMILLE = 700
    }
}
