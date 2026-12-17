@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.loop.Queue
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReadAddress
import com.ditchoom.transport.BufferSeat

/**
 * A stream's read buffer and where in it the bytes no block took yet are: [from] until [until]. It is the connection's
 * idle read buffer ([ROOM] bytes) until a frame needs more in one piece; then it grows, up to the frame's bound, and is
 * the connection's buffer again once what it keeps fits. Its fields are whoever's has the buffer, as its [ReadLend]
 * says: the loop writes them before it lends, a block's caller before it returns (a growth included), and the lend's
 * moves order the two. So one reader at a time sees kept bytes, and they are freed with the buffer.
 */
@Queue
internal class LentBytes(
    private val connection: CoreConnection,
) {
    // The connection keeps one idle read buffer: a stream takes it, and gives it back for the next stream to take.
    private var storage: ReadStorage = ReadStorage.Pooled(connection.edge.reads.take(ROOM, connection.bufferFactory))
    private var lent = bufferOf(storage)
    var address = addressOf(lent)
        private set

    /** The answer that lends the buffer, made once per buffer. */
    var answer = ReadNext.Lent(lent)
        private set

    /** How many bytes the buffer holds. */
    var room = ROOM
        private set

    var from = 0
        private set
    var until = 0
        private set

    /** The buffer has the bytes [from] until [until], for a read that still waits or the next one. */
    fun holds(
        from: Int,
        until: Int,
    ) {
        this.from = from
        this.until = until
    }

    /** The buffer shows a block the bytes [from] until [until]. */
    fun shows(
        from: Int,
        until: Int,
    ) {
        holds(from, until)
        lent.setLimit(until)
        lent.position(from)
    }

    /** Whether [bytes] is this buffer and not bytes the connection's end held. */
    fun isOwn(bytes: ReadBuffer): Boolean = bytes === lent

    /** A block returned: what it left after the buffer's position is kept or dropped, as [unread] says. */
    fun left(unread: Unread) {
        from =
            when (unread) {
                Unread.Kept -> lent.position().coerceIn(from, until)
                Unread.Dropped -> until
            }
    }

    /**
     * A block's caller, before it returns: the buffer holds [need] bytes in one piece, growing (by doubling, at most to
     * [ceiling]) when it holds fewer; a grown buffer whose kept bytes and [need] fit [ROOM] is the connection's again.
     * The kept bytes move to the new buffer's start.
     */
    fun fit(
        need: Int,
        ceiling: Int,
    ) {
        val kept = until - from
        if (need > room) {
            val size = maxOf(need, minOf(room * 2, ceiling))
            BufferSeat.grew(connection.bufferFactory, room.bytes, size.bytes)
            moveTo(ReadStorage.Grown(connection.bufferFactory.allocate(size.bytes)), size, kept)
        } else if (storage is ReadStorage.Grown && kept <= ROOM && need <= ROOM) {
            moveTo(ReadStorage.Pooled(connection.edge.reads.take(ROOM, connection.bufferFactory)), ROOM, kept)
        }
    }

    private fun moveTo(
        next: ReadStorage,
        size: Int,
        kept: Int,
    ) {
        val buffer = bufferOf(next)
        val at = addressOf(buffer)
        NativeBytes.copy(address + from, at, kept)
        release(storage)
        storage = next
        lent = buffer
        address = at
        answer = ReadNext.Lent(lent)
        room = size
        holds(0, kept)
    }

    /** Moves the kept bytes to the buffer's start, so the room after them is whole again. */
    fun compact() {
        val kept = until - from
        if (kept > 0) {
            // The buffer's limit is where the bytes end; moveWithin copes with the overlap of a run longer than its distance.
            shows(from, until)
            lent.moveWithin(from, 0, kept)
        }
        holds(0, kept)
    }

    /** Copies the kept bytes into [into], and says how many they are. */
    fun copyKeptTo(into: PlatformBuffer): Int {
        val kept = until - from
        if (kept > 0) {
            shows(from, until)
            into.write(lent)
        }
        return kept
    }

    /** Nobody has the buffer any more: it is the connection's idle read buffer again, or freed. */
    fun giveBack() = release(storage)

    private fun release(gone: ReadStorage) =
        when (gone) {
            is ReadStorage.Pooled -> connection.edge.reads.keep(gone.data, connection.edge.reads.homeOf(connection.bufferFactory))
            is ReadStorage.Grown -> gone.buffer.freeNativeMemory()
        }

    private fun addressOf(buffer: PlatformBuffer): Long =
        when (val at = NativeBytes.addressOf(buffer)) {
            is ReadAddress.At -> at.address
            is ReadAddress.NotAddressable -> {
                buffer.freeNativeMemory()
                raise(Raised.FactoryNotNative(buffer), QuicCloseCircumstance.Ended)
            }
        }

    companion object {
        /** The connection's idle read buffer: what a stream reads into until a frame needs more in one piece. */
        const val ROOM = 65_536
    }
}

/** The memory a stream's reads are in: the connection's idle read buffer, or one grown for a frame. */
private sealed interface ReadStorage {
    class Pooled(
        val data: ReadAnswer.Data,
    ) : ReadStorage

    class Grown(
        val buffer: PlatformBuffer,
    ) : ReadStorage
}

private fun bufferOf(storage: ReadStorage): PlatformBuffer =
    when (storage) {
        is ReadStorage.Pooled -> storage.data.buffer
        is ReadStorage.Grown -> storage.buffer
    }
