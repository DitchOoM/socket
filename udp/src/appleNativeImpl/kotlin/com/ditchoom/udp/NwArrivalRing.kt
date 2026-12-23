@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.udp

import platform.Foundation.NSData
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What the oldest slot of an [NwArrivalRing] holds. */
internal enum class NwArrivalKind {
    /** Nothing has arrived that the loop has not taken. */
    Waiting,

    /** A datagram, in the memory Network.framework gave it: kept alive until the loop copies it out. */
    Datagram,

    /** The connection was cancelled or failed: no datagram follows. */
    Ended,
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
    /** One stored block per connection: the slots are made once, and an arrival fills one in. Written by the producer before it moves [added]. */
    private class Slot {
        var kind = NwArrivalKind.Waiting
        var content: NSData = NOTHING
    }

    private val slots = Array(capacity) { Slot() }
    private val span = 2 * capacity
    private val added = AtomicInt(firstPosition.mod(span))
    private val taken = AtomicInt(firstPosition.mod(span))

    private fun after(position: Int): Int = if (position + 1 == span) 0 else position + 1

    /** Producer: whether one more fits. */
    fun hasRoom(): Boolean = (added.load() - taken.load()).mod(span) < capacity

    /** Producer, after [hasRoom]: a datagram. */
    fun addDatagram(content: NSData) {
        val at = added.load()
        val slot = slots[at % capacity]
        slot.content = content
        slot.kind = NwArrivalKind.Datagram
        added.store(after(at))
    }

    /** Producer, after [hasRoom]: the end of the connection. */
    fun addEnded() {
        val at = added.load()
        slots[at % capacity].kind = NwArrivalKind.Ended
        added.store(after(at))
    }

    /** Consumer: what the oldest arrival is, without taking it. */
    fun peek(): NwArrivalKind {
        val at = taken.load()
        return if (at == added.load()) NwArrivalKind.Waiting else slots[at % capacity].kind
    }

    /** Consumer: the datagram [peek] answered [NwArrivalKind.Datagram] for. */
    fun content(): NSData = slots[taken.load() % capacity].content

    /** Consumer: drops the arrival [peek] answered, so its memory is released. */
    fun pop() {
        val at = taken.load()
        val slot = slots[at % capacity]
        slot.content = NOTHING
        slot.kind = NwArrivalKind.Waiting
        taken.store(after(at))
    }

    private companion object {
        val NOTHING = NSData()
    }
}
