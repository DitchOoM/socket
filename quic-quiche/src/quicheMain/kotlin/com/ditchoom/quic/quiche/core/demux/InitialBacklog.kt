package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.udp.ArrivedOn
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/** What a held Initial is still for. */
internal enum class Standing {
    /** It waits for its turn to start a connection, or to reach the one a copy of it started. */
    Waiting,

    /** Its client went on under another id: at its turn it is dropped. */
    Withdrawn,
}

/** Whether the backlog took a datagram. */
internal enum class Held { Yes, Full }

/** What making a chunk of the backlog answered. */
internal sealed interface ChunkMade {
    /** At least [InitialBacklog.CHUNK_BYTES] of memory, for the backlog to keep. */
    class Made(
        val bytes: NativeBytes,
    ) : ChunkMade

    data object Refused : ChunkMade
}

/** [InitialBacklog.SLOTS_PER_CHUNK] slots in one block, filled and emptied in order. */
@LoopOnly
private class Chunk(
    bytes: NativeBytes,
) {
    private val slots = Array(InitialBacklog.SLOTS_PER_CHUNK) { bytes.window(it * InitialBacklog.SLOT_BYTES, InitialBacklog.SLOT_BYTES) }
    private val lengths = IntArray(InitialBacklog.SLOTS_PER_CHUNK)
    private val froms = Array(InitialBacklog.SLOTS_PER_CHUNK) { EMPTY }
    private val tos = Array<ArrivedOn>(InitialBacklog.SLOTS_PER_CHUNK) { ArrivedOn.Unreported }
    private val ons = IntArray(InitialBacklog.SLOTS_PER_CHUNK)

    // Each held Initial's destination id, as [CidRead] holds one.
    private val c0 = LongArray(InitialBacklog.SLOTS_PER_CHUNK)
    private val c1 = LongArray(InitialBacklog.SLOTS_PER_CHUNK)
    private val c2 = LongArray(InitialBacklog.SLOTS_PER_CHUNK)
    private val cidLengths = IntArray(InitialBacklog.SLOTS_PER_CHUNK)
    private val hashes = LongArray(InitialBacklog.SLOTS_PER_CHUNK)
    private val standings = Array(InitialBacklog.SLOTS_PER_CHUNK) { Standing.Waiting }
    private var read = 0
    private var written = 0

    fun hasRoom(): Boolean = written < InitialBacklog.SLOTS_PER_CHUNK

    /** How many of the Initials held here name [cid] and came [from]. */
    fun heldOf(
        cid: CidRead,
        from: PathKey,
    ): Int {
        var count = 0
        for (i in read until written) if (isOf(i, cid, from)) count++
        return count
    }

    /** Withdraws the waiting Initials here that name [cid] and came [from]; answers how many. */
    fun withdraw(
        cid: CidRead,
        from: PathKey,
    ): Int {
        var count = 0
        for (i in read until written) {
            if (isOf(i, cid, from)) {
                standings[i] = Standing.Withdrawn
                count++
            }
        }
        return count
    }

    private fun isOf(
        slot: Int,
        cid: CidRead,
        from: PathKey,
    ): Boolean = hashes[slot] == cid.hash && standings[slot] == Standing.Waiting && names(slot, cid) && froms[slot] == from

    private fun names(
        slot: Int,
        cid: CidRead,
    ): Boolean = cidLengths[slot] == cid.length && c0[slot] == cid.c0 && c1[slot] == cid.c1 && c2[slot] == cid.c2

    fun oldestHash(): Long = hashes[read]

    fun oldestStanding(): Standing = standings[read]

    fun put(
        cid: CidRead,
        datagram: NativeBytes,
        length: Int,
        from: PathKey,
        to: ArrivedOn,
        on: SocketTicket,
    ) {
        slots[written].copyFrom(datagram, 0, 0, length)
        lengths[written] = length
        froms[written] = from
        tos[written] = to
        ons[written] = on.value
        c0[written] = cid.c0
        c1[written] = cid.c1
        c2[written] = cid.c2
        cidLengths[written] = cid.length
        hashes[written] = cid.hash
        standings[written] = Standing.Waiting
        written++
    }

    fun oldest(): NativeBytes = slots[read]

    fun oldestLength(): Int = lengths[read]

    fun oldestFrom(): PathKey = froms[read]

    fun oldestTo(): ArrivedOn = tos[read]

    fun oldestOn(): SocketTicket = SocketTicket(ons[read])

    /** Drops the oldest datagram; answers whether the chunk is empty, and then starts it over. */
    fun dropOldest(): Emptied {
        froms[read] = EMPTY
        tos[read] = ArrivedOn.Unreported
        read++
        if (read < written) return Emptied.No
        read = 0
        written = 0
        return Emptied.Yes
    }
}

private enum class Emptied { Yes, No }

/** Whether the backlog has a slot for one more Initial. */
private enum class Tail { Room, Full }

/**
 * The Initials waiting for an admission chunk, oldest first, in chunks of [SLOTS_PER_CHUNK] slots: holding one copies it
 * into the next free slot. The backlog starts with one chunk and takes another from [chunks] only while Initials wait
 * past the ones it has, up to [capacity] slots; a chunk emptied is kept for the next wave, so the backlog holds the
 * chunks of its largest wave and a wave no larger allocates nothing. Each held Initial is known by its destination id and
 * its sender while it waits ([heldOf]), and no longer once it left ([dropOldest]). A sub-part of [Admission]; loop thread only.
 */
@LoopOnly
internal class InitialBacklog(
    private val capacity: Int,
    private val chunks: () -> ChunkMade,
) {
    private val filling = ArrayList<Chunk>()
    private val spare = ArrayList<Chunk>()
    private val maxChunks = (capacity + SLOTS_PER_CHUNK - 1) / SLOTS_PER_CHUNK
    private var made = 0

    /**
     * How many waiting Initials' ids fall on each of a power of two of counters, at least two for each slot of [capacity]: an id
     * whose counter is zero names no held Initial, and is told so without looking at one.
     */
    private val named = IntArray(maxOf(MIN_COUNTERS, (2 * minOf(capacity, MAX_COUNTED) - 1).takeHighestOneBit() shl 1))

    init {
        when (val first = chunks()) {
            is ChunkMade.Made -> spare.add(chunkOf(first.bytes))
            is ChunkMade.Refused -> Unit
        }
    }

    /** Datagrams held. */
    var size = 0
        private set

    /** How many of the waiting Initials name [cid] and came [from]: the copies and the other parts of one client's first flight. */
    fun heldOf(
        cid: CidRead,
        from: PathKey,
    ): Int {
        if (named[counterOf(cid.hash)] == 0) return 0
        var count = 0
        for (i in filling.indices) count += filling[i].heldOf(cid, from)
        return count
    }

    /** The client at [from] left the id [cid]: the Initials held that name it start nothing, and hold their slots until their turn. */
    fun withdraw(
        cid: CidRead,
        from: PathKey,
    ) {
        val counter = counterOf(cid.hash)
        if (named[counter] == 0) return
        for (i in filling.indices) named[counter] -= filling[i].withdraw(cid, from)
    }

    private fun counterOf(hash: Long): Int = hash.toInt() and (named.size - 1)

    /**
     * Copies the first [length] bytes of [datagram], whose destination id is [cid], which came [from] and arrived [to] on
     * the socket [on] names, to the back of the backlog.
     */
    fun hold(
        cid: CidRead,
        datagram: NativeBytes,
        length: Int,
        from: PathKey,
        to: ArrivedOn,
        on: SocketTicket,
    ): Held {
        if (size == capacity || length > SLOT_BYTES || tail() == Tail.Full) return Held.Full
        filling[filling.size - 1].put(cid, datagram, length, from, to, on)
        named[counterOf(cid.hash)]++
        size++
        return Held.Yes
    }

    /** The oldest datagram held, valid until [dropOldest]. */
    fun oldest(): NativeBytes = filling[0].oldest()

    fun oldestLength(): Int = filling[0].oldestLength()

    fun oldestStanding(): Standing = filling[0].oldestStanding()

    fun oldestFrom(): PathKey = filling[0].oldestFrom()

    fun oldestTo(): ArrivedOn = filling[0].oldestTo()

    fun oldestOn(): SocketTicket = filling[0].oldestOn()

    fun dropOldest() {
        val head = filling[0]
        when (head.oldestStanding()) {
            Standing.Waiting -> named[counterOf(head.oldestHash())]--
            Standing.Withdrawn -> Unit
        }
        size--
        when (head.dropOldest()) {
            Emptied.No -> Unit
            Emptied.Yes -> spare.add(filling.removeAt(0))
        }
    }

    /** Makes room at the back: the newest chunk's next slot, else a spare chunk or a new one. */
    private fun tail(): Tail {
        if (filling.isNotEmpty() && filling[filling.size - 1].hasRoom()) return Tail.Room
        if (spare.isNotEmpty()) {
            filling.add(spare.removeAt(spare.size - 1))
            return Tail.Room
        }
        if (made == maxChunks) return Tail.Full
        return when (val grown = chunks()) {
            is ChunkMade.Made -> {
                filling.add(chunkOf(grown.bytes))
                Tail.Room
            }
            is ChunkMade.Refused -> Tail.Full
        }
    }

    private fun chunkOf(bytes: NativeBytes): Chunk {
        made++
        return Chunk(bytes)
    }

    companion object {
        /** A slot holds the largest datagram the server receives. */
        const val SLOT_BYTES = 1500

        /** A chunk is one of the buffer pool's size classes, packed with slots. */
        const val CHUNK_BYTES = 128 * 1024
        const val SLOTS_PER_CHUNK = CHUNK_BYTES / SLOT_BYTES

        /** The fewest id counters a backlog keeps. */
        private const val MIN_COUNTERS = 16

        /** Past this capacity the counters grow no more: they only spare a look, and a larger backlog looks more often. */
        private const val MAX_COUNTED = 1 shl 16
    }
}

/** What an empty slot holds instead of a sender; never read. */
private val EMPTY = PathKey(family = 0, port = 0, hi = 0L, lo = 0L)
