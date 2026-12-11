package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.observe.LoopOnly
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.SocketTicket

/** Whether the hold took a datagram. */
internal enum class EarlyHeld { Yes, No }

/** The hold's memory: not made until a datagram is first held, then kept, or refused for good. */
private enum class EarlyMemory { Unmade, Made, Refused }

/**
 * The 0-RTT datagrams that came with an Initial still held for admission, kept apart from the Initials' backlog so they
 * never take an Initial's room: only one whose destination id is a held Initial's, at most [PER_INITIAL] per Initial
 * and [SLOTS] in all. A full hold makes room for an Initial holding fewer by dropping the newest datagram of the
 * Initial holding the most, so a few Initials cannot keep every slot: each Initial waiting is sure of a fair share.
 * Each datagram goes to the connection its Initial started once it is admitted; an Initial refused, or one no longer
 * waited for, lets go of its datagrams at once. A sub-part of [Admission]; loop thread only.
 */
@LoopOnly
internal class EarlyHold(
    private val chunk: () -> ChunkMade,
) {
    private var memory = EarlyMemory.Unmade
    private var slots: Array<NativeBytes> = emptyArray()

    // The ids of the held Initials the hold waits for, newest last; for each, how many datagrams it holds and how many
    // copies of that Initial the backlog holds.
    private val expected = CidRows(EXPECTED)
    private val perInitial = IntArray(EXPECTED)
    private val copies = IntArray(EXPECTED)

    // The held datagrams, in arrival order: each one's id, length, sender and the socket it arrived on.
    private val held = CidRows(SLOTS)
    private val lengths = IntArray(SLOTS)
    private val froms = Array(SLOTS) { NONE }
    private val ons = IntArray(SLOTS)
    private var taking = EarlyHeld.No
    private var takenAt = 0

    /** A copy of the Initial whose destination id is [cid] was held for admission: its 0-RTT may wait with it. */
    fun expect(cid: CidRead) {
        val row = expected.rowOf(cid)
        if (row < expected.size) {
            copies[row]++
            return
        }
        if (expected.size == EXPECTED) dropInitial(0)
        perInitial[expected.size] = 0
        copies[expected.size] = 1
        expected.add(cid)
    }

    /**
     * Holds [datagram], whose destination id is [cid], which arrived on the socket [on] names, if a held Initial named
     * that id and has room for it.
     */
    fun hold(
        cid: CidRead,
        datagram: NativeBytes,
        length: Int,
        from: PathKey,
        on: SocketTicket,
    ): EarlyHeld {
        val initial = expected.rowOf(cid)
        if (initial == expected.size || length > InitialBacklog.SLOT_BYTES || perInitial[initial] == PER_INITIAL) return EarlyHeld.No
        when (made()) {
            EarlyMemory.Made -> Unit
            EarlyMemory.Unmade, EarlyMemory.Refused -> return EarlyHeld.No
        }
        when (roomFor(initial)) {
            EarlyHeld.Yes -> Unit
            EarlyHeld.No -> return EarlyHeld.No
        }
        slots[held.size].copyFrom(datagram, 0, 0, length)
        lengths[held.size] = length
        froms[held.size] = from
        ons[held.size] = on.value
        held.add(cid)
        perInitial[initial]++
        return EarlyHeld.Yes
    }

    /**
     * Takes the oldest datagram held for the Initial whose id is [cid], which [taken], [takenLength], [takenFrom] and [takenOn] read
     * until the next call; [EarlyHeld.No] once none is left.
     */
    fun take(cid: CidRead): EarlyHeld {
        when (taking) {
            EarlyHeld.Yes -> removeHeld(takenAt)
            EarlyHeld.No -> Unit
        }
        if (!held.has(cid)) return EarlyHeld.No
        takenAt = held.rowOf(cid)
        taking = EarlyHeld.Yes
        return EarlyHeld.Yes
    }

    fun taken(): NativeBytes = slots[takenAt]

    fun takenLength(): Int = lengths[takenAt]

    fun takenFrom(): PathKey = froms[takenAt]

    fun takenOn(): SocketTicket = SocketTicket(ons[takenAt])

    /**
     * A copy of the Initial whose id is [cid] left the backlog, admitted or refused: once no copy is left the Initial is
     * no longer waited for, and what it still holds is dropped. Answers how many datagrams were dropped.
     */
    fun settle(cid: CidRead): Int {
        val row = expected.rowOf(cid)
        if (row == expected.size) return 0
        copies[row]--
        return if (copies[row] == 0) dropInitial(row) else 0
    }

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

    /**
     * Room for one more datagram of the Initial at row [initial]: a free slot, or the slot of the newest datagram of the
     * Initial holding the most, when that one holds at least two more than [initial], so two Initials never trade a slot
     * back and forth.
     */
    private fun roomFor(initial: Int): EarlyHeld {
        if (held.size < SLOTS) return EarlyHeld.Yes
        var most = 0
        for (row in 1 until expected.size) if (perInitial[row] > perInitial[most]) most = row
        if (perInitial[most] < perInitial[initial] + 2) return EarlyHeld.No
        removeHeld(held.lastRowOf(expected, most))
        return EarlyHeld.Yes
    }

    /** Drops the Initial at [row] and every datagram it holds; answers how many datagrams. */
    private fun dropInitial(row: Int): Int {
        var dropped = 0
        for (at in held.size - 1 downTo 0) {
            if (held.sameAt(at, expected, row)) {
                removeHeld(at)
                dropped++
            }
        }
        dropExpected(row)
        return dropped
    }

    private fun dropExpected(at: Int) {
        expected.removeAt(at)
        for (i in at until expected.size) {
            perInitial[i] = perInitial[i + 1]
            copies[i] = copies[i + 1]
        }
    }

    /** Removes the datagram at [at], counted off the Initial it waits with. */
    private fun removeHeld(at: Int) {
        val initial = expected.rowOfRow(held, at)
        if (initial < expected.size) perInitial[initial]--
        for (i in at until held.size - 1) {
            slots[i].copyFrom(slots[i + 1], 0, 0, lengths[i + 1])
            lengths[i] = lengths[i + 1]
            froms[i] = froms[i + 1]
            ons[i] = ons[i + 1]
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

        /** Held Initials waited for at once; past that the oldest one and its datagrams are dropped. */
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

    /** The first row holding the id [other] holds at [row], or [size] when none does. */
    fun rowOfRow(
        other: CidRows,
        row: Int,
    ): Int {
        var i = 0
        while (i < size && !sameAt(i, other, row)) i++
        return i
    }

    /** The last row holding the id [other] holds at [row]; one does. */
    fun lastRowOf(
        other: CidRows,
        row: Int,
    ): Int {
        var i = size - 1
        while (i > 0 && !sameAt(i, other, row)) i--
        return i
    }

    /** Whether row [at] holds the id [other] holds at [row]. */
    fun sameAt(
        at: Int,
        other: CidRows,
        row: Int,
    ): Boolean = lengths[at] == other.lengths[row] && c0[at] == other.c0[row] && c1[at] == other.c1[row] && c2[at] == other.c2[row]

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
