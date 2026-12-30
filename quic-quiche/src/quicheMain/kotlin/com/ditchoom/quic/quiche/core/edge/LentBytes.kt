@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.Queue
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.core.conn.Rested
import com.ditchoom.quic.quiche.core.conn.RestedRun
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.transport.BufferSeat

/**
 * The bytes a stream's reader is lent, [from] until [until], and the memory they are in, which is had only while there are bytes: it is
 * taken when quiche is asked for some ([comes]) and goes back when the last of them was taken, so a stream that waits, and a connection at
 * rest, hold none. It is an idle read buffer ([ROOM] bytes, [IdleRead]) until a frame needs more in one piece; then it is one as
 * large, up to the frame's bound. Its fields are whoever's has the bytes, as its [ReadLend] or [StreamInbox] says: the loop writes
 * them before it lends, a block's caller before it returns, and the lend's moves order the two. So one reader at a time sees kept
 * bytes, and they are freed with the buffer.
 */
@Queue
internal class LentBytes(
    private val idle: IdleRead,
    private val factory: BufferFactory,
) {
    private var storage: ReadStorage = ReadStorage.Nothing
    private var address = NOWHERE

    /** How many bytes the buffer holds, or will once there are bytes. */
    var room = ROOM
        private set

    var from = 0
        private set
    var until = 0
        private set

    /** The answer that lends the bytes, made once per buffer. */
    val answer: ReadNext.Lent get() = memory().answer

    /** Where the loop reads the next bytes to. */
    fun freeAt(): Long = address + until

    /** The loop is about to ask quiche for the stream's bytes: it has memory for them from here, until [settles] finds that none came. */
    fun comes() {
        when (storage) {
            is ReadStorage.Live -> return
            is ReadStorage.Nothing -> Unit
            // What the connection's end left: quiche has nothing to add, and the bytes held are not written over.
            is ReadStorage.InHand, is ReadStorage.Resting -> nothingToLend()
        }
        val made = if (room == ROOM) idle.take(ROOM, factory) else ReadStorage.Grown(factory.allocate(room.bytes))
        address = addressOf(made.buffer)
        storage = made
    }

    /** The loop read [more] bytes after those kept. */
    fun grewBy(more: Int) {
        until += more
    }

    /** The loop read what there was: with nothing kept the memory goes back. */
    fun settles() {
        if (from == until) empties()
    }

    /** The buffer has the bytes [from] until [until], for a read that still waits or the next one; with none the memory goes back. */
    fun holds(
        from: Int,
        until: Int,
    ) {
        this.from = from
        this.until = until
        settles()
    }

    /** The buffer shows a block the bytes [from] until [until]. */
    fun shows(
        from: Int,
        until: Int,
    ) {
        this.from = from
        this.until = until
        val lent = memory().buffer
        lent.setLimit(until)
        lent.position(from)
    }

    /** How many bytes no block took yet. */
    fun kept(): Int =
        when (val now = storage) {
            is ReadStorage.Live, is ReadStorage.Nothing -> until - from
            is ReadStorage.InHand -> until - from + now.rested.remaining
            is ReadStorage.Resting -> now.rested.remaining
        }

    /** Whether [bytes] is this buffer and not bytes the connection's end held: a pool may have made those of a buffer that went back. */
    fun isOwn(bytes: ReadBuffer): Boolean =
        when (val now = storage) {
            is ReadStorage.InMemory -> bytes === now.buffer
            is ReadStorage.Resting, is ReadStorage.Nothing -> false
        }

    /** A block returned: what it left after the buffer's position is kept or dropped, as [unread] says. */
    fun left(unread: Unread) {
        from =
            when (unread) {
                Unread.Kept -> memory().buffer.position().coerceIn(from, until)
                Unread.Dropped -> until
            }
    }

    /**
     * A block's caller, before it returns: the next bytes find room for [need] in one piece. The buffer grows (by doubling, at most to
     * [ceiling]) when it holds fewer, and is an idle one again once the kept bytes and [need] fit [ROOM]. The kept bytes move to
     * the new buffer's start; with none kept the memory goes back now.
     */
    fun fit(
        need: Int,
        ceiling: Int,
    ) {
        // Nothing more comes after the end: what a block left of its copy goes back to rest as it is.
        if (storage is ReadStorage.InHand) return
        val kept = until - from
        val size =
            when {
                need > room -> maxOf(need, minOf(room * 2, ceiling))
                kept <= ROOM && need <= ROOM -> ROOM
                else -> room
            }
        if (size > room) BufferSeat.grew(factory, room.bytes, size.bytes)
        if (kept == 0) {
            empties()
        } else if (size != room) {
            moveTo(size, kept)
        }
        room = size
    }

    private fun moveTo(
        size: Int,
        kept: Int,
    ) {
        val next = if (size == ROOM) idle.take(ROOM, factory) else ReadStorage.Grown(factory.allocate(size.bytes))
        val at = addressOf(next.buffer)
        NativeBytes.copy(address + from, at, kept)
        release(storage)
        storage = next
        address = at
        from = 0
        until = kept
    }

    /**
     * After the connection's end: what is kept rests, in memory nobody has to give back, and the buffer goes back. [follows] puts what the end held of
     * the stream behind it, so a reader finds all that was received in one place, wherever quiche or a block had left it.
     */
    inline fun rest(follows: (RestedRun) -> Unit) {
        val rested = resting()
        follows(rested)
        rests(rested)
    }

    /** What is kept, as it rests. */
    fun resting(): RestedRun =
        when (val now = storage) {
            is ReadStorage.Nothing -> RestedRun()
            is ReadStorage.Resting -> now.rested
            is ReadStorage.InHand -> now.rested.also { it.back(until - from) }
            is ReadStorage.Live -> RestedRun().also { if (until > from) it.add(Rested.of(now.buffer, from, until - from)) }
        }

    fun rests(rested: RestedRun) {
        val done = storage
        storage = if (rested.remaining == 0) ReadStorage.Nothing else ReadStorage.Resting(rested)
        address = NOWHERE
        from = 0
        until = 0
        release(done)
    }

    /** What rests, or the next of it, [need] bytes at least, is copied to memory of the connection's for the read that has it now. */
    fun inHand(need: Int) {
        val now = storage
        if (now !is ReadStorage.Resting) return
        val buffer = now.rested.lend(need, factory)
        storage = ReadStorage.InHand(buffer, now.rested)
        from = 0
        until = buffer.limit()
    }

    /** Whether a reader that has the bytes in hand sees all there are: what rests behind them is shown it once it is lent more. */
    fun shown(): Shown =
        when (val now = storage) {
            is ReadStorage.InHand -> if (now.rested.remaining > 0) Shown.Part else Shown.All
            is ReadStorage.Live, is ReadStorage.Resting, is ReadStorage.Nothing -> Shown.All
        }

    /** Moves the kept bytes to the buffer's start, so the room after them is whole again. */
    fun compact() {
        val kept = until - from
        if (from == 0 || kept == 0) return
        // The buffer's limit is where the bytes end; moveWithin copes with the overlap of a run longer than its distance.
        shows(from, until)
        memory().buffer.moveWithin(from, 0, kept)
        from = 0
        until = kept
    }

    /** Nobody has the bytes any more: they are dropped and their memory goes back. */
    fun giveBack() {
        empties()
        room = ROOM
    }

    private fun empties() {
        val gone = storage
        storage = ReadStorage.Nothing
        address = NOWHERE
        from = 0
        until = 0
        release(gone)
    }

    private fun memory(): ReadStorage.InMemory =
        when (val now = storage) {
            is ReadStorage.InMemory -> now
            is ReadStorage.Resting, is ReadStorage.Nothing -> nothingToLend()
        }

    private fun release(gone: ReadStorage) =
        when (gone) {
            is IdleBuffer -> idle.keep(gone, factory)
            is ReadStorage.Grown -> gone.buffer.freeNativeMemory()
            is ReadStorage.InHand -> gone.buffer.freeNativeMemory()
            is ReadStorage.Resting, is ReadStorage.Nothing -> Unit
        }

    private fun addressOf(buffer: PlatformBuffer): Long =
        NativeBytes.writingTo(buffer, { it }) {
            buffer.freeNativeMemory()
            raise(Raised.FactoryNotNative(buffer), QuicCloseCircumstance.Ended)
        }

    companion object {
        /** An idle read buffer: what a stream reads into until a frame needs more in one piece. */
        const val ROOM = 65_536

        /** The loop has no memory to read into. */
        private const val NOWHERE = 0L
    }
}

/** Whether a reader is shown every byte there is, or more wait behind those in its hand. */
internal enum class Shown { All, Part }

/**
 * The memory a stream's bytes are in: an idle read buffer ([IdleBuffer]) or one as large as a frame. What the reads left when the
 * connection ended rests, and a read after the end has a copy of the next of it in hand.
 */
internal sealed interface ReadStorage {
    /** Memory a block can be lent. */
    sealed class InMemory(
        val buffer: PlatformBuffer,
    ) : ReadStorage {
        /** What lends it. */
        val answer = ReadNext.Lent(buffer)
    }

    /** Memory the loop reads into. */
    sealed class Live(
        buffer: PlatformBuffer,
    ) : InMemory(buffer)

    class Grown(
        buffer: PlatformBuffer,
    ) : Live(buffer)

    class Resting(
        val rested: RestedRun,
    ) : ReadStorage

    class InHand(
        buffer: PlatformBuffer,
        val rested: RestedRun,
    ) : InMemory(buffer)

    /** No bytes, and no memory. */
    data object Nothing : ReadStorage
}
