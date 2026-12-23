package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.quic.quiche.core.loop.DatagramClass

/**
 * The runs of the process's I/O pool that the shared client loops hold for themselves, counted by the loops that are started now: a loop of
 * a datagram class holds the same number of runs whenever and by whatever it was started, so what is resident is the sum over the started
 * loops, and not a count taken after a warm-up. A run above it belongs to a class (or to the library, which a class exercised).
 */
internal class LoopResidents {
    private val perLoop = LinkedHashMap<DatagramClass, Int>()

    /** A loop of [datagrams] holds [runs] runs for itself: the change in the pool's count when one started on a pool that held nothing else. */
    fun measured(
        datagrams: DatagramClass,
        runs: Int,
    ) {
        perLoop[datagrams] = runs
    }

    /** The runs held by [started] loops, by their datagram class. */
    fun of(started: Map<DatagramClass, Int>): Int = started.entries.sumOf { (datagrams, loops) -> loops * (perLoop[datagrams] ?: 0) }

    override fun toString(): String = perLoop.toString()
}
