package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.core.udp.NativeBytes

/**
 * A stream's read buffer and where in it the bytes no block took yet are: [from] until [until]. The loop takes one from
 * the connection's pool ([ROOM] bytes) when a read waits, and it goes back once nothing is kept, so a stream with
 * nothing to read holds none. A frame that needs more in one piece grows it, up to the frame's bound, until what it
 * keeps fits again. Its fields are whoever's has the buffer, as its [ReadLend] says: the loop writes them before it
 * lends, a block's caller before it returns (a growth or a give-back included), and the lend's moves order the two. So
 * one reader at a time sees kept bytes, and no side reaches a buffer that went back.
 */
@Queue
internal class LentBytes(
    pool: StreamMemory,
) {
    private val storage = EdgeRoom(pool).also { it.nextTake(START) }

    /** The furthest the kept bytes reached in the buffer held now: what the next one's size is learned from. */
    private var peak = 0

    /** The size of the next buffer taken: a stream that fills what it has is given more, one that does not, less. */
    private var next = START

    /** The answer that lends the buffer, made once per stream. */
    val answer = ReadNext.Lent(this)

    val address: Long get() = storage.address

    /** How many bytes the buffer holds, or the next one taken. */
    val room: Int get() = storage.room

    var from = 0
        private set
    var until = 0
        private set

    fun lent(): ReadBuffer = storage.held()

    /** The loop, for a read that waits: there is a buffer to read into. */
    fun ready() = storage.ready()

    /** The buffer has the bytes [from] until [until], for a read that still waits or the next one. */
    fun holds(
        from: Int,
        until: Int,
    ) {
        this.from = from
        this.until = until
        if (until > peak) peak = until
    }

    /**
     * The loop read until the buffer was full with more perhaps to come: it holds four times as much, to [ROOM], and
     * the kept bytes are moved to its start. A stream reading in bulk is at [ROOM] after two moves of what it kept.
     */
    fun grow() {
        moveTo(minOf(ROOM, room * 4), until - from)
    }

    /** Whether the buffer is as large as a stream is given without a frame that needs more. */
    fun isFull(): Boolean = room >= ROOM

    /** The buffer shows a block the bytes [from] until [until]. */
    fun shows(
        from: Int,
        until: Int,
    ) {
        holds(from, until)
        val lent = storage.held()
        lent.setLimit(until)
        lent.position(from)
    }

    /** Whether [bytes] is this buffer and not bytes the connection's end held. */
    fun isOwn(bytes: ReadBuffer): Boolean = storage.holds(bytes)

    /** A block returned: what it left after the buffer's position is kept or dropped, as [unread] says. */
    fun left(unread: Unread) {
        from =
            when (unread) {
                Unread.Kept -> storage.held().position().coerceIn(from, until)
                Unread.Dropped -> until
            }
    }

    /**
     * A block's caller, before it returns: the buffer holds [need] bytes in one piece, growing (by doubling, at most to
     * [ceiling]) when it holds fewer; else one with nothing kept goes back, and a grown one whose kept bytes fit [ROOM]
     * is that size again. The kept bytes move to the new buffer's start.
     */
    fun fit(
        need: Int,
        ceiling: Int,
    ) {
        val kept = until - from
        if (need > room) {
            moveTo(maxOf(need, minOf(room * 2, ceiling)), kept)
        } else if (need <= ROOM) {
            if (kept == 0) {
                rest()
            } else if (room > ROOM && kept <= ROOM) {
                moveTo(ROOM, kept)
            }
        }
    }

    /** The loop read nothing for a read that waits: a buffer with nothing kept goes back, but one grown for a frame. */
    fun restIfEmpty() {
        if (from == until && room <= ROOM) rest()
    }

    private fun rest() {
        holds(0, 0)
        giveBackLearning()
    }

    /** The buffer goes back, and the next is the size this one proved: as large if it was used past a quarter, else a quarter of it. */
    private fun giveBackLearning() {
        next = if (peak * 4 > room) minOf(room, ROOM) else maxOf(START, room / 4)
        peak = 0
        storage.giveBack(next)
    }

    private fun moveTo(
        size: Int,
        kept: Int,
    ) {
        storage.moveTo(size, from, kept)
        holds(0, kept)
    }

    /** Moves the kept bytes to the buffer's start, so the room after them is whole again. */
    fun compact() {
        val kept = until - from
        var moved = 0
        // Each step copies into bytes it does not read from: a kept run longer than its distance moves in steps.
        while (moved < kept) {
            val step = minOf(from, kept - moved)
            NativeBytes.copy(address + from + moved, address + moved, step)
            moved += step
        }
        holds(0, kept)
    }

    /** Copies the kept bytes into [into], and says how many they are. */
    fun copyKeptTo(into: PlatformBuffer): Int {
        val kept = until - from
        if (kept > 0) {
            shows(from, until)
            into.write(storage.held())
        }
        return kept
    }

    /** Nobody has the buffer any more: it goes back, if there is one. */
    fun giveBack() = giveBackLearning()

    companion object {
        /** What a stream's first read buffer holds: the pool's smallest class, enough for a small message. */
        const val START = 4_096

        /** What a stream reads into until a frame needs more in one piece. */
        const val ROOM = 65_536
    }
}
