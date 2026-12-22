@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.udp

import platform.Foundation.NSData
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What one receive callback of a Network.framework connection handed over. */
internal sealed interface NwArrival {
    /** A datagram, in the memory Network.framework gave it: kept alive until the loop copies it out. */
    class Datagram(
        val content: NSData,
    ) : NwArrival

    /** The connection was cancelled or failed: no datagram follows. */
    data object Ended : NwArrival

    /** Nothing has arrived that the loop has not taken. */
    data object Waiting : NwArrival
}

/**
 * A bounded single-producer, single-consumer ring between a connection's receive callback (one in flight at a time, so one
 * producer) and the loop that reads the link. The callback adds only while [hasRoom]; the loop takes oldest first.
 *
 * Each position counts in `0 until 2 * capacity` and wraps there, never at the end of the Int range: a counter that
 * wrapped at 2^31 would break the slot sequence for every capacity that is not a power of two, and `%` of a negative
 * number is negative. The distance between the two positions, taken modulo `2 * capacity`, is the count of waiting
 * arrivals (0..capacity), so a full ring and an empty one stay apart. [firstPosition] only lets a test begin anywhere.
 */
internal class NwArrivalRing(
    private val capacity: Int,
    firstPosition: Int = 0,
) {
    private val slots = AtomicArray(Array<NwArrival>(capacity) { NwArrival.Waiting })
    private val span = 2 * capacity
    private val added = AtomicInt(firstPosition.mod(span))
    private val taken = AtomicInt(firstPosition.mod(span))

    private fun after(position: Int): Int = if (position + 1 == span) 0 else position + 1

    /** Producer: whether one more fits. */
    fun hasRoom(): Boolean = (added.load() - taken.load()).mod(span) < capacity

    /** Producer, after [hasRoom]. */
    fun add(arrival: NwArrival) {
        val at = added.load()
        slots.storeAt(at % capacity, arrival)
        added.store(after(at))
    }

    /** Consumer: the oldest arrival, without taking it. */
    fun peek(): NwArrival {
        val at = taken.load()
        return if (at == added.load()) NwArrival.Waiting else slots.loadAt(at % capacity)
    }

    /** Consumer: drops the arrival [peek] answered, so its memory is released. */
    fun pop() {
        val at = taken.load()
        slots.storeAt(at % capacity, NwArrival.Waiting)
        taken.store(after(at))
    }
}
