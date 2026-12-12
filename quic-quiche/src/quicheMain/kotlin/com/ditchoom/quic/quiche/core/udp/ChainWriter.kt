package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.quic.quiche.core.observe.CallerSide

/**
 * The [WriteBuffer] a caller's encoder writes one stream value through, over [links]. A range of another buffer is
 * copied in by its address, with no view of it ([write] of a range). Positions are the value's own,
 * from zero, and a seek may go back into any link, so a length patched in after the body lands in place. A primitive,
 * a byte run or a UTF-8 sequence that straddles two links is written across them byte by byte. Past [most] bytes
 * nothing more is kept, only counted, so a value too large is known by [needed] with no exception thrown. Nothing
 * written here is the loop's until the queue publishes the links.
 */
@CallerSide
internal class ChainWriter(
    private val most: Int,
    fresh: (Int) -> PlatformBuffer,
    release: (PlatformBuffer) -> Unit,
) : WriteBuffer,
    ValueWriter {
    val links = ChainLinks(most, fresh, release)
    private var at = 0
    private var reach = 0

    /** Starts a value: what the encoder writes next is at position zero. */
    fun begun(): ChainWriter = also { resetForWrite() }

    /** The bytes the value needs: where the encoder left the position, or the furthest any write reached. */
    fun needed(): Int = maxOf(reach, at)

    /** Whether [length] bytes from the position all land in one link, which is then aimed at. */
    private fun inOneLink(length: Int): Boolean = links.locate(at) == LinkPlacement.Kept && at + length <= links.linkEnd

    private fun moved(length: Int) {
        at += length
        if (at > reach) reach = at
    }

    private fun putAt(
        index: Int,
        byte: Byte,
    ) {
        when (links.locate(index)) {
            LinkPlacement.Kept -> links.aimed()[links.linkStart + index - links.linkBase] = byte
            LinkPlacement.Counted -> Unit
        }
    }

    /** The slow path: [length] bytes of [value], most significant first unless [order] is little-endian, each on its own. */
    private fun spread(
        value: Long,
        length: Int,
        order: ByteOrder,
    ) {
        val littleEndian = order == ByteOrder.LITTLE_ENDIAN
        for (k in 0 until length) {
            val shift = if (littleEndian) k * Byte.SIZE_BITS else (length - 1 - k) * Byte.SIZE_BITS
            putAt(at + k, (value shr shift).toByte())
        }
        moved(length)
    }

    /** The aimed link's chunk, its position at the writer's. */
    private fun aimed(): PlatformBuffer = links.aimed().also { it.position(links.linkStart + at - links.linkBase) }

    override val byteOrder: ByteOrder get() = links.aimed().byteOrder

    override fun position(): Int = at

    override fun position(newPosition: Int) {
        zeroUpTo(newPosition)
        at = newPosition
    }

    /**
     * A write may start past everything written, leaving a gap the encoder never wrote; the chunks are pool memory that
     * another connection used, so the gap is zeroed as it opens and no byte sent is anyone else's.
     */
    private fun zeroUpTo(index: Int) {
        if (index <= reach) return
        // Past [most] nothing is kept, so there is nothing to zero.
        val end = minOf(index, most)
        var gap = reach
        while (gap < end) {
            when (links.locate(gap)) {
                LinkPlacement.Kept -> {
                    val run = minOf(end, links.linkEnd) - gap
                    links.aimed().fill(links.linkStart + gap - links.linkBase, run, 0)
                    gap += run
                }
                LinkPlacement.Counted -> gap++
            }
        }
        reach = index
    }

    /** A gibibyte past [most]: an encoder never meets it, and what it writes past [most] is only counted. */
    override fun limit(): Int = most + PAST_MOST

    override fun setLimit(limit: Int) = Unit

    override fun resetForWrite() {
        at = 0
        reach = 0
    }

    override fun writeByte(byte: Byte): WriteBuffer {
        putAt(at, byte)
        moved(Byte.SIZE_BYTES)
        return this
    }

    override fun writeShort(short: Short): WriteBuffer {
        if (inOneLink(Short.SIZE_BYTES)) {
            aimed().writeShort(short)
            moved(Short.SIZE_BYTES)
        } else {
            spread(short.toLong(), Short.SIZE_BYTES, byteOrder)
        }
        return this
    }

    override fun writeInt(int: Int): WriteBuffer {
        if (inOneLink(Int.SIZE_BYTES)) {
            aimed().writeInt(int)
            moved(Int.SIZE_BYTES)
        } else {
            spread(int.toLong(), Int.SIZE_BYTES, byteOrder)
        }
        return this
    }

    override fun writeLong(long: Long): WriteBuffer {
        if (inOneLink(Long.SIZE_BYTES)) {
            aimed().writeLong(long)
            moved(Long.SIZE_BYTES)
        } else {
            spread(long, Long.SIZE_BYTES, byteOrder)
        }
        return this
    }

    override fun set(
        index: Int,
        byte: Byte,
    ): WriteBuffer {
        zeroUpTo(index)
        putAt(index, byte)
        if (index + 1 > reach) reach = index + 1
        return this
    }

    // WriteBuffer's bulk write takes the caller's array; nothing here allocates one.
    @Suppress("NoByteArrayInProd")
    override fun writeBytes(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): WriteBuffer {
        var done = 0
        while (done < length) {
            if (links.locate(at) == LinkPlacement.Counted) {
                moved(length - done)
                return this
            }
            val piece = minOf(length - done, links.linkEnd - at)
            aimed().writeBytes(bytes, offset + done, piece)
            moved(piece)
            done += piece
        }
        return this
    }

    /** Takes [buffer]'s remaining bytes and moves it to its limit, as [WriteBuffer.write] does; its limit is never moved. */
    override fun write(buffer: ReadBuffer) {
        val length = buffer.remaining()
        if (length == 0) return
        if (inOneLink(length)) {
            aimed().write(buffer)
            moved(length)
            return
        }
        write(buffer, buffer.position(), length)
        buffer.position(buffer.limit())
    }

    /** Copies [length] bytes of [source] from its index [sourceOffset] across the links, by address where there is one. */
    override fun write(
        source: ReadBuffer,
        sourceOffset: Int,
        length: Int,
    ) {
        var done = 0
        while (done < length) {
            if (links.locate(at) == LinkPlacement.Counted) {
                moved(length - done)
                return
            }
            val piece = minOf(length - done, links.linkEnd - at)
            copyPiece(source, sourceOffset + done, piece)
            moved(piece)
            done += piece
        }
    }

    /**
     * [length] bytes of [from] at its index [start] into the aimed link at the position; [from] is not moved. The
     * destination is the chunk's index [into]; [WriteBuffer.set] moves no position.
     */
    private fun copyPiece(
        from: ReadBuffer,
        start: Int,
        length: Int,
    ) {
        val chunk = links.aimed()
        val into = links.linkStart + at - links.linkBase
        chunk.set(into, from, start, length)
    }

    private companion object {
        const val PAST_MOST = 1 shl 30
    }
}
