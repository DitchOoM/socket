package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.core.udp.NativeBytes
import com.ditchoom.socket.quic.core.udp.ReadAddress

/**
 * A stream's read buffer ([ROOM] bytes) and where in it the bytes no block took yet are: [from] until [until]. They
 * are whoever's has the buffer, as its [ReadLend] says: the loop writes them before it lends, a block's caller before
 * it returns, and the lend's moves order the two. So one reader at a time sees kept bytes, and they are freed with
 * the buffer.
 */
@Queue
internal class LentBytes(
    private val connection: CoreConnection,
    private val stream: QuicStreamId,
) {
    // The connection keeps one idle read buffer: a stream takes it, and gives it back for the next stream to take.
    private val held = connection.edge.reads.take(ROOM, connection.bufferFactory)
    private val lent = held.buffer
    val address =
        when (val at = NativeBytes.addressOf(lent)) {
            is ReadAddress.At -> at.address
            is ReadAddress.NotAddressable -> {
                lent.freeNativeMemory()
                raise(Raised.FactoryNotNative(lent), QuicCloseCircumstance.Ended)
            }
        }

    /** The answer that lends the buffer, made once. */
    val answer = ReadNext.Lent(lent)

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
            into.write(lent)
        }
        return kept
    }

    /** Nobody has the buffer any more: it is the connection's idle read buffer again, or freed. */
    fun giveBack() = connection.edge.reads.keep(held)

    companion object {
        const val ROOM = 65_536
    }
}
