@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Confined
import com.ditchoom.io.loop.Published
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.quic.quiche.core.stream.DrainSlot
import com.ditchoom.quic.quiche.core.udp.MadeMemory
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.sansio.PassCounter
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The memory every connection on one loop shares, so a connection holds none of its own for datagrams: the slots a
 * datagram is copied into while a caller is inside its connection, the slots stream data nobody reads is dropped into,
 * and the flight recorders' payload arena. Sized per loop, not per connection: a loop copies or records only what it
 * carries, whatever the number of connections. The [copies] are the first copy slots; [more] makes another slot's
 * memory the first time every earlier one is in use, up to [COPY_CAP], and [close] frees what it made.
 */
@Confined
internal class LoopMemory(
    copies: List<NativeBytes>,
    drains: List<NativeBytes>,
    val arena: FlightArena,
    more: () -> MadeMemory,
) {
    /** The count of the passes of the loop this memory belongs to: what a fact made on the loop carries. */
    var passes: PassCounter = PassCounter()
        private set

    /** This memory belongs to the loop that counts its passes in [counter]. */
    fun countedBy(counter: PassCounter): LoopMemory = also { passes = counter }

    val slots = CopySlots(copies, COPY_CAP, more)

    val drains = FixedPool(drains.size) { DrainSlot(it, drains[it].address, drains[it].capacity) }

    /** The read buffers its connections keep between two reads. */
    val reads = ReadsAtRest()

    /** With the loop's other shared memory: the copy slots' memory made on use is freed, a lent slot's once it is given back. */
    fun close() = slots.close()

    companion object {
        /** Copy slots made with the loop: callers inside connections of one loop at once, each with datagrams arriving. */
        const val COPY_SLOTS = 64

        /**
         * Copy slots a loop holds at most, made on use past [COPY_SLOTS]: so many datagrams arrive while one caller is
         * inside that the loop takes a slot faster than callers give them back. A caller held inside a connection while a
         * warmed 8 MB download kept arriving saw 493 and 680 copies before it left (it no longer acknowledged, so
         * the sender stopped at its congestion window); 1024 holds that with room, and at most 1024 × 1500 B (1.5 MB) of a
         * loop's native memory, kept until the loop stops, and only once a hold that deep happened.
         */
        const val COPY_CAP = 1024

        /** Drain slots per loop: callers inside connections of one loop at once, each dropping a stream's data. */
        const val DRAIN_SLOTS = 4

        /** A drain slot's size: a drain reads as many times as it takes. */
        const val DRAIN_BYTES = 4 * 1024

        /** Flight payload per loop: a walk's handshakes on a client loop, the recent datagrams on a server's. */
        const val ARENA_BYTES = 256 * 1024
    }
}

/** What [FlightArena.hex] answers. */
internal sealed interface ArenaRead {
    class Hex(
        val text: String,
    ) : ArenaRead

    /** Later writes reached the payload: the record keeps its length and time, not its bytes. */
    data object Overwritten : ArenaRead
}

/**
 * Datagram payload the flight recorders of one loop's connections write into, as a ring. A writer reserves its bytes
 * with one atomic add, so threads inside different connections write at once without waiting; a record keeps the
 * absolute position its payload starts at, and a payload later writes reached reads as [ArenaRead.Overwritten].
 */
@Published
internal class FlightArena(
    private val bytes: NativeBytes,
) {
    private val written = AtomicLong(0L)

    /** Bytes copied here since it was made. */
    val writtenBytes: Long get() = written.load()
    val capacity: Int get() = bytes.capacity

    /** Copies at most [capacity] bytes of the datagram; answers the absolute position they start at. */
    fun write(
        from: NativeBytes,
        offset: Int,
        length: Int,
    ): Long {
        val kept = minOf(length, capacity)
        val at = written.fetchAndAdd(kept.toLong())
        val start = (at % capacity).toInt()
        val first = minOf(kept, capacity - start)
        bytes.copyFrom(from, offset, start, first)
        if (first < kept) bytes.copyFrom(from, offset + first, 0, kept - first)
        return at
    }

    /** The payload of [length] bytes written at [at], read before any later write reached it, or that one did. */
    fun hex(
        at: Long,
        length: Int,
    ): ArenaRead {
        if (overwritten(at)) return ArenaRead.Overwritten
        val kept = minOf(length, capacity)
        val out = StringBuilder(kept * 2)
        var k = 0
        while (k < kept) {
            val from = ((at + k) % capacity).toInt()
            if (kept - k >= WORD && capacity - from >= WORD && from % WORD == 0) {
                // Eight bytes in one read, at a multiple of eight as 32-bit ARM wants it (every supported target stores a word least
                // significant byte first): the byte at a time was
                // most of the time of a dump in the native debug binary, a call into memory each.
                val word = bytes.longAt(from)
                for (j in 0 until WORD) {
                    val b = ((word ushr (BITS * j)) and BYTE_MASK.toLong()).toInt()
                    out.append(HEX[b ushr 4]).append(HEX[b and 0xF])
                }
                k += WORD
            } else {
                val b = bytes.byteAt(from)
                out.append(HEX[b ushr 4]).append(HEX[b and 0xF])
                k++
            }
        }
        return if (reachedWhileReading(at)) ArenaRead.Overwritten else ArenaRead.Hex(out.toString())
    }

    private fun overwritten(at: Long): Boolean = written.load() > at + capacity

    /** An atomic add of nothing, not a load: the reads of the bytes before it may not pass it, and a writer adds before it writes. */
    private fun reachedWhileReading(at: Long): Boolean = written.fetchAndAdd(0L) > at + capacity

    private companion object {
        const val HEX = "0123456789abcdef"
        const val WORD = 8
        const val BITS = 8
        const val BYTE_MASK = 0xFF
    }
}
