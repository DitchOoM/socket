@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.trace

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.conn.FlightArena
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.trace.TraceDirection
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicLongArray
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What an entry of a [TraceRing] holds: an entry that goes into its lane as it is, or a connection's datagram. */
internal sealed interface Queued {
    data object Nothing : Queued

    /** Made once for a connection, and held by the entry of each of its datagrams. */
    class Datagrams(
        val sink: OffLoopTraceSink,
        val peer: PathKey,
    ) : Queued
}

/** Told of an event of [OffLoopTraceSink] that was let go, recorded at a time in nanoseconds: an interface, so that none is boxed. */
internal fun interface Lost {
    fun lost(
        sink: OffLoopTraceSink,
        atNanos: Long,
    )
}

/**
 * What waits to be sorted: [capacity] entries made once, any number of threads putting and letting go, one taking. A datagram is put as
 * its time, length and path, with its bytes copied into [payloads]: no object is made of it until it is taken, and no text
 * until its sink is called, so recording one costs its loop a copy.
 *
 * Each entry carries the turn it is ready for (a bounded queue after D. Vyukov): a thread claims a place with one
 * compare-and-set and never waits for another thread.
 *
 * What is let go is counted as lost before its entry is free, and none is taken while an earlier one is still being let go: an entry taken
 * knows how many of its recorder's were lost in front of it ([Sorted.lostBefore]).
 */
@Published
internal class TraceRing(
    val capacity: Int,
    private val payloads: FlightArena,
) {
    private val turns = AtomicLongArray(LongArray(capacity) { it.toLong() })
    private val puts = AtomicLong(0L)
    private val takes = AtomicLong(0L)

    /** The taker's own: every entry before this place is taken, or let go of and counted. */
    private var counted = 0L

    private val held = Array<Queued>(capacity) { Queued.Nothing }
    private val times = LongArray(capacity)
    private val starts = LongArray(capacity)

    /** The datagram's length, negative for one sent. */
    private val lengths = IntArray(capacity)

    /** Bytes of datagrams copied into the memory since the ring was made. */
    val writtenBytes: Long get() = payloads.writtenBytes

    /** Where the datagram taken last ends in the memory. */
    private val takenBytes = AtomicLong(0L)

    /** Entries put so far. */
    val putSoFar: Long get() = puts.load()

    /** Whether half the entries, or half the memory, wait to be taken. */
    fun halfFull(): Boolean =
        puts.load() - takes.load() >= capacity / 2 || payloads.writtenBytes - takenBytes.load() >= payloads.capacity / 2

    /** Whether nothing waits: an entry a thread is still putting counts as waiting. */
    val isEmpty: Boolean get() = takes.load() >= puts.load()

    /** Puts [event]; false where every entry is taken. */
    fun put(event: Sorted.Event): Boolean {
        val place = claim()
        if (place < 0) return false
        val i = at(place)
        held[i] = event
        turns.storeAt(i, place + 1)
        return true
    }

    /** Puts a datagram of [from], copying its bytes; false, with nothing copied, where every entry is taken. */
    fun put(
        from: Queued.Datagrams,
        direction: TraceDirection,
        atNanos: Long,
        bytes: NativeBytes,
        offset: Int,
        length: Int,
    ): Boolean {
        val place = claim()
        if (place < 0) return false
        val i = at(place)
        held[i] = from
        times[i] = atNanos
        lengths[i] = if (direction == TraceDirection.Out) length.inv() else length
        starts[i] = payloads.write(bytes, offset, length)
        turns.storeAt(i, place + 1)
        return true
    }

    /** Hands the oldest entry to [to]; false where none is ready, or one before it is still being let go. One thread at a time. */
    fun takeOldest(to: (Sorted) -> Unit): Boolean {
        var lost: Long
        var place: Long
        do {
            place = oldest()
            if (place < 0 || !allCountedBefore(place)) return false
            // Read before the claim: once that succeeds, nothing behind this entry was let go of by then, so nothing behind it is in the number.
            lost = lostOf(held[at(place)])
        } while (!takes.compareAndSet(place, place + 1))
        when (val what = held[at(place)]) {
            is Queued.Nothing -> release(place)
            is Sorted.Event -> {
                release(place)
                what.lostBefore = lost
                to(what)
            }
            is Queued.Datagrams -> {
                val i = at(place)
                val length = lengthAt(i)
                val direction = if (lengths[i] < 0) TraceDirection.Out else TraceDirection.In
                val datagram = Sorted.Datagram(what, direction, times[i], starts[i], length)
                takenBytes.store(starts[i] + length)
                release(place)
                datagram.lostBefore = lost
                to(datagram)
            }
        }
        return true
    }

    /** Lets go of the oldest entry, which is [lost]; false where none is ready. */
    fun evictOldest(lost: Lost): Boolean {
        val place = claimOldest()
        if (place < 0) return false
        val nanos = times[at(place)]
        val what = held[at(place)]
        // Before the entry is free: that is how [takeOldest] sees that it is counted.
        when (what) {
            is Queued.Nothing -> Unit
            is Sorted.Event -> lost.lost(what.from, what.atNanos)
            is Queued.Datagrams -> lost.lost(what.sink, nanos)
        }
        release(place)
        return true
    }

    private fun at(place: Long): Int = (place % capacity).toInt()

    private fun claim(): Long {
        while (true) {
            val place = puts.load()
            val turn = turns.loadAt(at(place))
            when {
                turn == place -> if (puts.compareAndSet(place, place + 1)) return place
                turn < place -> return NONE
            }
        }
    }

    private fun claimOldest(): Long {
        while (true) {
            val place = oldest()
            if (place < 0 || takes.compareAndSet(place, place + 1)) return place
        }
    }

    /** The place of the oldest entry, or [NONE] where it is not ready. */
    private fun oldest(): Long {
        while (true) {
            val place = takes.load()
            val turn = turns.loadAt(at(place))
            when {
                turn == place + 1 -> return place
                turn < place + 1 -> return NONE
            }
        }
    }

    /** Whether everything before [place] is taken, or let go of and counted. Looks at each entry once, however many were let go. */
    private fun allCountedBefore(place: Long): Boolean {
        // An entry that was put into again was free before: of those the last time round tells enough.
        var next = maxOf(counted, place - capacity)
        while (next < place && turns.loadAt(at(next)) >= next + capacity) next++
        counted = next
        return next == place
    }

    private fun lostOf(what: Queued): Long =
        when (what) {
            is Queued.Nothing -> 0L
            is Sorted.Event -> what.from.unsorted.count
            is Queued.Datagrams -> what.sink.unsorted.count
        }

    private fun lengthAt(i: Int): Int = if (lengths[i] < 0) lengths[i].inv() else lengths[i]

    private fun release(place: Long) {
        val i = at(place)
        held[i] = Queued.Nothing
        turns.storeAt(i, place + capacity)
    }

    private companion object {
        /** Every entry is taken, or none is ready. */
        const val NONE = -1L
    }
}
