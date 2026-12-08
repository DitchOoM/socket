package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.core.udp.NativeBytes

/**
 * A stream's receive memory: a buffer of [pool]'s while the stream is busy, else none. It starts at [LentBytes.START]
 * and [grow]s fourfold while reads fill it, to [LentBytes.ROOM], so a stream that moves small messages holds a small
 * buffer and a bulk stream reaches the large one in two reads. It goes back, wiped as far as it was written, when the
 * stream has been idle ([IdleSweep]) or ends; the next one is the size this one proved.
 *
 * Not thread-safe: it is whoever's has the stream's bytes, the loop's or the caller's, and their hand-offs order the
 * two. So a buffer goes back once, and only its holder, who puts it back before handing the bytes on, can reach it.
 */
@Queue
internal class EdgeRoom(
    private val pool: StreamMemory,
) {
    private var memory: Any = NoMemory

    /** The address of the buffer held. */
    var address = 0L
        private set

    /** How many bytes the buffer holds, or the next one taken. */
    var room = LentBytes.START
        private set

    /** The furthest any byte of the buffer held was written: what goes back wiped. */
    private var written = 0

    /** The buffer held: there is one while there are bytes to read. */
    fun held(): PlatformBuffer {
        val now = memory
        check(now is PlatformBuffer)
        return now
    }

    fun holds(buffer: Any): Boolean = memory === buffer

    /** Whether a buffer is held. */
    fun isHeld(): Boolean = memory !== NoMemory

    /** Holds [size] bytes, the next take's unless told, or what is held already. */
    fun ready(size: Int = room) {
        if (memory === NoMemory) keep(pool.take(size), size)
    }

    /** Bytes up to [end] of the buffer are written now. */
    fun wrote(end: Int) {
        if (end > written) written = end
    }

    /** Whether the buffer is as large as a stream is given without a frame that needs more. */
    fun isFull(): Boolean = room >= LentBytes.ROOM

    /** The buffer holds [size] bytes instead of what it held, whose [kept] bytes from [from] are the new buffer's first. */
    fun moveTo(
        size: Int,
        from: Int,
        kept: Int,
    ) {
        val was = held()
        val at = address
        val wasWritten = written
        keep(pool.take(size), size)
        NativeBytes.copy(at + from, address, kept)
        written = kept
        pool.giveBack(was, wasWritten)
    }

    /** Four times as large, to [LentBytes.ROOM], with the [kept] bytes from [from] moved to its start. */
    fun grow(
        from: Int,
        kept: Int,
    ) = moveTo(minOf(LentBytes.ROOM, room * 4), from, kept)

    /**
     * Nothing is kept: the buffer goes back, if one is held. The next is as large as this one if it was written past a
     * quarter of it, else a quarter of it, never below [LentBytes.START].
     */
    fun giveBack() {
        val was = memory
        if (was is PlatformBuffer) {
            memory = NoMemory
            room = if (written * 4 > room) minOf(room, LentBytes.ROOM) else maxOf(LentBytes.START, room / 4)
            val used = written
            written = 0
            pool.giveBack(was, used)
        }
    }

    private fun keep(
        buffer: PlatformBuffer,
        size: Int,
    ) {
        address =
            NativeBytes.addressing(
                buffer,
                at = { it },
                notAddressable = { raise(Raised.FactoryNotNative(buffer), QuicCloseCircumstance.Ended) },
            )
        memory = buffer
        room = size
        written = 0
    }
}

/** A stream that holds no buffer. */
private object NoMemory
