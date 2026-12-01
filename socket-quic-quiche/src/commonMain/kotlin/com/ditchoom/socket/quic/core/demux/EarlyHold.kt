package com.ditchoom.socket.quic.core.demux

import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.core.observe.LoopOnly
import com.ditchoom.socket.quic.core.udp.NativeBytes

/** Whether the hold took a datagram. */
internal enum class EarlyHeld { Yes, No }

/** The hold's memory: not made until a datagram is first held, then kept, or refused for good. */
private enum class EarlyMemory { Unmade, Made, Refused }

/**
 * The long-header datagrams (a client's 0-RTT) that came with an Initial still held for admission, kept apart from the
 * Initials' backlog so they never take an Initial's room: only one whose destination id is a held Initial's, at most
 * [PER_INITIAL] per Initial and [SLOTS] in all. Each goes to the connection its Initial started once it is admitted;
 * what is left once the backlog empties is dropped. A sub-part of [Admission]; loop thread only.
 */
@LoopOnly
internal class EarlyHold(
    private val chunk: () -> ChunkMade,
) {
    private var memory = EarlyMemory.Unmade
    private var slots: Array<NativeBytes> = emptyArray()

    // The ids of the held Initials the hold waits for, newest last, and how many datagrams each has held.
    private val expected = CidRows(EXPECTED)
    private val perInitial = IntArray(EXPECTED)

    // The held datagrams, in arrival order: each one's id, length and sender.
    private val held = CidRows(SLOTS)
    private val lengths = IntArray(SLOTS)
    private val froms = Array(SLOTS) { NONE }
    private var taking = EarlyHeld.No
    private var takenAt = 0

    /** An Initial whose destination id is [cid] was held for admission: its 0-RTT may wait with it. */
    fun expect(cid: CidRead) {
        if (expected.size == EXPECTED) dropExpected(0)
        perInitial[expected.size] = 0
        expected.add(cid)
    }

    /** Holds [datagram], whose destination id is [cid], if a held Initial named that id and has room for it. */
    fun hold(
        cid: CidRead,
        datagram: NativeBytes,
        length: Int,
        from: PathKey,
    ): EarlyHeld {
        if (!expected.has(cid) || held.size == SLOTS || length > InitialBacklog.SLOT_BYTES) return EarlyHeld.No
        val initial = expected.rowOf(cid)
        if (perInitial[initial] == PER_INITIAL) return EarlyHeld.No
        when (made()) {
            EarlyMemory.Made -> Unit
            EarlyMemory.Unmade, EarlyMemory.Refused -> return EarlyHeld.No
        }
        slots[held.size].copyFrom(datagram, 0, 0, length)
        lengths[held.size] = length
        froms[held.size] = from
        held.add(cid)
        perInitial[initial]++
        return EarlyHeld.Yes
    }

    /**
     * Takes the oldest datagram held for the Initial whose id is [cid], which [taken], [takenLength] and [takenFrom] read
     * until the next call; [EarlyHeld.No] once none is left, when the Initial is no longer waited for.
     */
    fun take(cid: CidRead): EarlyHeld {
        when (taking) {
            EarlyHeld.Yes -> removeHeld(takenAt)
            EarlyHeld.No -> Unit
        }
        if (held.has(cid)) {
            takenAt = held.rowOf(cid)
            taking = EarlyHeld.Yes
            return EarlyHeld.Yes
        }
        if (expected.has(cid)) dropExpected(expected.rowOf(cid))
        return EarlyHeld.No
    }

    fun taken(): NativeBytes = slots[takenAt]

    fun takenLength(): Int = lengths[takenAt]

    fun takenFrom(): PathKey = froms[takenAt]

    /** The backlog emptied: nothing held is waited for any more. Answers how many datagrams were dropped. */
    fun clear(): Int {
        val dropped = held.size
        taking = EarlyHeld.No
        while (held.size > 0) removeHeld(held.size - 1)
        while (expected.size > 0) dropExpected(expected.size - 1)
        return dropped
    }

    /** Datagrams held: diagnostics and tests. */
    val size: Int get() = held.size

    private fun made(): EarlyMemory {
        if (memory == EarlyMemory.Unmade) {
            memory =
                when (val grown = chunk()) {
                    is ChunkMade.Made -> {
                        slots = Array(SLOTS) { grown.bytes.window(it * InitialBacklog.SLOT_BYTES, InitialBacklog.SLOT_BYTES) }
                        EarlyMemory.Made
                    }
                    is ChunkMade.Refused -> EarlyMemory.Refused
                }
        }
        return memory
    }

    private fun dropExpected(at: Int) {
        expected.removeAt(at)
        for (i in at until expected.size) perInitial[i] = perInitial[i + 1]
    }

    private fun removeHeld(at: Int) {
        for (i in at until held.size - 1) {
            slots[i].copyFrom(slots[i + 1], 0, 0, lengths[i + 1])
            lengths[i] = lengths[i + 1]
            froms[i] = froms[i + 1]
        }
        froms[held.size - 1] = NONE
        held.removeAt(at)
        taking = EarlyHeld.No
    }

    companion object {
        /** Datagrams a held Initial may have waiting with it: a client's first flight, an initial window (RFC 9002 §7.2). */
        const val PER_INITIAL = 10

        /** Datagrams held in all. */
        const val SLOTS = 32

        /** Held Initials waited for at once; past that the oldest one's datagrams are no longer taken. */
        const val EXPECTED = 16

        /** The memory one hold takes, once. */
        const val BYTES = SLOTS * InitialBacklog.SLOT_BYTES
    }
}

/** Connection ids in rows, appended and removed in place: no allocation once made. Loop thread only. */
@LoopOnly
private class CidRows(
    capacity: Int,
) {
    private val c0 = LongArray(capacity)
    private val c1 = LongArray(capacity)
    private val c2 = LongArray(capacity)
    private val lengths = IntArray(capacity)
    var size = 0
        private set

    fun add(cid: CidRead) {
        c0[size] = cid.c0
        c1[size] = cid.c1
        c2[size] = cid.c2
        lengths[size] = cid.length
        size++
    }

    fun has(cid: CidRead): Boolean = rowOf(cid) < size

    /** The row holding [cid], or [size] when none does. */
    fun rowOf(cid: CidRead): Int {
        var i = 0
        while (i < size && !(lengths[i] == cid.length && c0[i] == cid.c0 && c1[i] == cid.c1 && c2[i] == cid.c2)) i++
        return i
    }

    fun removeAt(at: Int) {
        for (i in at until size - 1) {
            c0[i] = c0[i + 1]
            c1[i] = c1[i + 1]
            c2[i] = c2[i + 1]
            lengths[i] = lengths[i + 1]
        }
        size--
    }
}

/** What an empty row holds instead of a sender; never read. */
private val NONE = PathKey(family = 0, port = 0, hi = 0L, lo = 0L)
