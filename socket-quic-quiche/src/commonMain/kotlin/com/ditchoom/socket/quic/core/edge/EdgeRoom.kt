package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.core.udp.NativeBytes

/**
 * A stream's receive memory: a buffer of [pool]'s while the stream has bytes to hold, else none. Not thread-safe: it
 * is whoever's has the stream's bytes, the loop's or the caller's, and their hand-offs order the two. So a buffer goes
 * back once, and only its holder, who puts it back before handing the bytes on, can reach it.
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
    var room = LentBytes.ROOM
        private set

    /** The buffer held: there is one while there are bytes to read. */
    fun held(): PlatformBuffer {
        val now = memory
        check(now is PlatformBuffer)
        return now
    }

    fun holds(buffer: Any): Boolean = memory === buffer

    /** Holds [size] bytes, the next take's unless told, or what is held already. */
    fun ready(size: Int = room) {
        if (memory === NoMemory) keep(pool.takeReadable(size), size)
    }

    /** Holds [size] bytes instead of what it held, whose [kept] bytes from [from] are the new buffer's first. */
    fun moveTo(
        size: Int,
        from: Int,
        kept: Int,
    ) {
        val was = held()
        val at = address
        keep(pool.takeReadable(size), size)
        NativeBytes.copy(at + from, address, kept)
        pool.giveBack(was)
    }

    /** The buffer the next take holds is [size] bytes, while none is held. */
    fun nextTake(size: Int) {
        if (memory === NoMemory) room = size
    }

    /** Nothing is kept: the buffer goes back, if one is held, and [next] is the size of the next one. */
    fun giveBack(next: Int = LentBytes.ROOM) {
        val was = memory
        if (was is PlatformBuffer) {
            memory = NoMemory
            room = next
            pool.giveBack(was)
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
    }
}

/** A stream that holds no buffer. */
private object NoMemory
