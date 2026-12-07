package com.ditchoom.socket.quic.core.loop

import com.ditchoom.socket.quic.core.observe.Confined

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
    /** The densest loop not busy for [busyPermille] of its time, then a fresh loop: see [LoopChoice]. */
    class Dense(
        val busyPermille: Int = LoopChoice.BUSY_PERMILLE,
    ) : LoopPlacing

    /** Every loop started before any takes a second connection, then the one with the fewest. */
    data object Spread : LoopPlacing
}

/**
 * Which of a set's loops takes the next connection, offered each slot in turn: the alive loop with the most connections
 * that is not busy keeps load dense, since a loop serving many connections reads, sends and wakes for them together;
 * with each started loop busy, a loop not started yet; with every loop started and busy, the one with the fewest.
 */
@Confined
internal class LoopChoice(
    placing: LoopPlacing,
) {
    /** Spread counts every started loop as busy. */
    private val busyPermille =
        when (placing) {
            is LoopPlacing.Dense -> placing.busyPermille
            is LoopPlacing.Spread -> 0
        }

    private var dense: Pick = Pick.None
    private var fewest: Pick = Pick.None
    private var unstarted: Pick = Pick.None

    fun unstarted(index: Int) {
        if (unstarted === Pick.None) unstarted = Pick.At(index, 0L)
    }

    fun running(
        index: Int,
        connections: Long,
        busy: Int,
    ) {
        if (busy < busyPermille && morePicked(dense, connections)) dense = Pick.At(index, connections)
        if (fewerPicked(fewest, connections)) fewest = Pick.At(index, connections)
    }

    /** The slot chosen; offered no slot at all, the first. */
    fun chosen(): Int {
        for (pick in arrayOf(dense, unstarted, fewest)) if (pick is Pick.At) return pick.index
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
