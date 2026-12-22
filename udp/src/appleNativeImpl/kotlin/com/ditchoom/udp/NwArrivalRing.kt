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
 */
internal class NwArrivalRing(
    private val capacity: Int,
    firstPosition: Int = 0,
) {
    private val slots = AtomicArray(Array<NwArrival>(capacity) { NwArrival.Waiting })
    private val added = AtomicInt(firstPosition)
    private val taken = AtomicInt(firstPosition)

    /** Producer: whether one more fits. */
    fun hasRoom(): Boolean = added.load() - taken.load() < capacity

    /** Producer, after [hasRoom]. */
    fun add(arrival: NwArrival) {
        val at = added.load()
        slots.storeAt(at % capacity, arrival)
        added.store(at + 1)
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
        taken.store(at + 1)
    }
}
