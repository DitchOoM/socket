package com.ditchoom.socket.quic.core.udp

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.socket.quic.core.observe.CallerSide

/**
 * The [WriteBuffer] a caller's encoder writes one value through: bytes that fall within the first [room] bytes from
 * [start] in [into] are kept there; a write that would pass [room] keeps nothing and is only counted. So an encoder meets
 * no limit it could reach, and a value too large for the room is known by its count, [needed], with no exception thrown.
 * Positions are the value's own, from zero. [aim] points it at other memory, so one writer serves every value of its
 * sender.
 */
@CallerSide
internal class PastEndWriter(
    private var into: PlatformBuffer,
    private var room: Int,
) : WriteBuffer {
    private var start = 0
    private var at = 0
    private var reach = 0

    /** Points the writer at [room] bytes of [into] from [start], for the next value. */
    fun aim(
        into: PlatformBuffer,
        start: Int,
        room: Int,
    ) {
        this.into = into
        this.start = start
        this.room = room
        at = 0
        reach = 0
    }

    /** The bytes the value needs: where the encoder left the position, or the furthest any write reached. */
    fun needed(): Int = maxOf(reach, at)

    /** Leaves [into] holding the value's bytes, from its start to where the encoder ended, ready to be read. */
    fun flip() {
        into.position(start + at)
        into.resetForRead()
    }

    override val byteOrder: ByteOrder get() = into.byteOrder

    override fun position(): Int = at

    override fun position(newPosition: Int) {
        zeroUpTo(newPosition)
        at = newPosition
    }

    /**
     * A write may start past everything written, leaving a gap the encoder never wrote; [into] is memory a datagram
     * before this one (or another connection's, from a shared pool) filled, so the gap is zeroed as it opens.
     */
    private fun zeroUpTo(index: Int) {
        if (index <= reach) return
        // Past the room nothing is kept, so there is nothing to zero.
        for (gap in reach until minOf(index, room)) into[start + gap] = 0
        reach = index
    }

    /** A gibibyte past the room: an encoder never meets it, and what it writes past the room is only counted. */
    override fun limit(): Int = room + PAST_ROOM

    override fun setLimit(limit: Int) = Unit

    override fun resetForWrite() {
        at = 0
        reach = 0
    }

    /** The bytes of [into] the value may take. */
    fun room(): Int = room

    /** Starts the next value at the start of [into], which it may take [room] bytes of, at most its capacity. */
    fun restart(room: Int) {
        this.room = room
        start = 0
        into.resetForWrite()
        resetForWrite()
    }

    /** Whether [length] bytes from the position stay within the room; either way the position moves past them. */
    private fun takes(length: Int): Placement {
        val end = at + length
        if (end > reach) reach = end
        val fits = if (end <= room) Placement.Kept else Placement.Counted
        if (fits == Placement.Kept) into.position(start + at)
        at = end
        return fits
    }

    override fun writeByte(byte: Byte): WriteBuffer {
        when (takes(Byte.SIZE_BYTES)) {
            Placement.Kept -> into.writeByte(byte)
            Placement.Counted -> Unit
        }
        return this
    }

    override fun writeShort(short: Short): WriteBuffer {
        when (takes(Short.SIZE_BYTES)) {
            Placement.Kept -> into.writeShort(short)
            Placement.Counted -> Unit
        }
        return this
    }

    override fun writeInt(int: Int): WriteBuffer {
        when (takes(Int.SIZE_BYTES)) {
            Placement.Kept -> into.writeInt(int)
            Placement.Counted -> Unit
        }
        return this
    }

    override fun writeLong(long: Long): WriteBuffer {
        when (takes(Long.SIZE_BYTES)) {
            Placement.Kept -> into.writeLong(long)
            Placement.Counted -> Unit
        }
        return this
    }

    override fun set(
        index: Int,
        byte: Byte,
    ): WriteBuffer {
        zeroUpTo(index)
        if (index + 1 > reach) reach = index + 1
        if (index < room) into[start + index] = byte
        return this
    }

    // WriteBuffer's bulk write takes the caller's array; nothing here allocates one.
    @Suppress("NoByteArrayInProd")
    override fun writeBytes(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): WriteBuffer {
        when (takes(length)) {
            Placement.Kept -> into.writeBytes(bytes, offset, length)
            Placement.Counted -> Unit
        }
        return this
    }

    /** UTF-8 is counted exactly before it is written; another charset at its most bytes per character. */
    override fun writeString(
        text: CharSequence,
        charset: Charset,
    ): WriteBuffer {
        val most = if (charset == Charset.UTF8) utf8Bytes(text) else (text.length * charset.maxBytesPerChar).toInt()
        when (takes(most)) {
            // A platform may write fewer than counted (a lone surrogate): the position is where the string ended.
            Placement.Kept -> at = into.writeString(text, charset).position() - start
            Placement.Counted -> Unit
        }
        return this
    }

    /** Takes [buffer]'s remaining bytes and moves it to its limit, as [WriteBuffer.write] does. */
    override fun write(buffer: ReadBuffer) {
        when (takes(buffer.remaining())) {
            Placement.Kept -> into.write(buffer)
            Placement.Counted -> buffer.position(buffer.limit())
        }
    }

    private enum class Placement { Kept, Counted }

    private companion object {
        const val PAST_ROOM = 1 shl 30
    }
}

/** The UTF-8 length of [text] from [from], a lone surrogate counted as three bytes, the most a platform writes for one. */
internal fun utf8Bytes(
    text: CharSequence,
    from: Int = 0,
): Int {
    var bytes = 0
    var i = from
    while (i < text.length) {
        val c = text[i]
        when {
            c.code < 0x80 -> bytes += 1
            c.code < 0x800 -> bytes += 2
            c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate() -> {
                bytes += 4
                i++
            }
            else -> bytes += 3
        }
        i++
    }
    return bytes
}
