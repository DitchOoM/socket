package com.ditchoom.socket.quic.core.udp

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.socket.quic.RangeWriter
import com.ditchoom.socket.quic.core.observe.CallerSide

/**
 * The [WriteBuffer] a caller's encoder writes one stream value through, over [links]. A range of another buffer is
 * copied in by its address, with no view of it ([writeRange]). Positions are the value's own,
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
) : RangeWriter,
    ValueWriter {
    val links = ChainLinks(most, fresh, release)
    private var at = 0
    private var reach = 0
    private val window = TextWindow()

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
        for (gap in reach until minOf(index, most)) putAt(gap, 0)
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
        writeRange(buffer, buffer.position(), length)
        buffer.position(buffer.limit())
    }

    /** Copies [length] bytes of [source] from its index [from] across the links, by address where there is one. */
    override fun writeRange(
        source: ReadBuffer,
        from: Int,
        length: Int,
    ) {
        var done = 0
        while (done < length) {
            if (links.locate(at) == LinkPlacement.Counted) {
                moved(length - done)
                return
            }
            val piece = minOf(length - done, links.linkEnd - at)
            copyPiece(source, from + done, piece)
            moved(piece)
            done += piece
        }
    }

    /** [length] bytes of [from] at its index [start] into the aimed link at the position; [from] is not moved. */
    private fun copyPiece(
        from: ReadBuffer,
        start: Int,
        length: Int,
    ) {
        val chunk = links.aimed()
        val into = links.linkStart + at - links.linkBase
        NativeBytes.addressing(
            chunk,
            at = { address -> NativeBytes.copyBufferOwned(from, start, length, chunk, address + into) },
            notAddressable = { for (i in 0 until length) chunk[into + i] = from[start + i] },
        )
    }

    /**
     * UTF-8 goes straight into a link while it fits there; the one sequence that straddles two links is encoded here
     * and placed byte by byte. Another charset is written whole when its most bytes fit the link, else encoded aside
     * into pool memory and copied across.
     */
    override fun writeString(
        text: CharSequence,
        charset: Charset,
    ): WriteBuffer {
        if (charset != Charset.UTF8) return writeEncoded(text, charset)
        var from = 0
        while (from < text.length) {
            if (links.locate(at) == LinkPlacement.Counted) {
                moved(utf8Bytes(text, from))
                return this
            }
            val room = links.linkEnd - at
            val to = if ((text.length - from) * UTF8_MOST_PER_CHAR <= room) text.length else utf8Fitting(text, from, room)
            from =
                when {
                    to > from -> {
                        val chunk = aimed()
                        val was = chunk.position()
                        // A platform may write fewer than counted (a lone surrogate): the position is where the run ended.
                        chunk.writeString(window.over(text, from, to), Charset.UTF8)
                        moved(chunk.position() - was)
                        to
                    }
                    loneAt(text, from) -> {
                        // Whatever the platform writes for a lone surrogate, or throws, through pool memory.
                        encodedAside(window.over(text, from, from + 1), Charset.UTF8, UTF8_MOST_PER_CHAR)
                        from + 1
                    }
                    else -> {
                        val length = utf8LengthAt(text, from)
                        spread(utf8BytesAt(text, from), length, ByteOrder.BIG_ENDIAN)
                        from + if (length == 4) 2 else 1
                    }
                }
        }
        return this
    }

    private fun writeEncoded(
        text: CharSequence,
        charset: Charset,
    ): WriteBuffer {
        val most = (text.length * charset.maxBytesPerChar).toInt()
        when {
            links.locate(at) == LinkPlacement.Counted -> moved(most)
            at + most <= links.linkEnd -> {
                val chunk = aimed()
                val was = chunk.position()
                chunk.writeString(text, charset)
                moved(chunk.position() - was)
            }
            else -> encodedAside(text, charset, most)
        }
        return this
    }

    /** Encodes [text] into pool memory of [most] bytes, then copies what it took across the links. */
    private fun encodedAside(
        text: CharSequence,
        charset: Charset,
        most: Int,
    ) {
        val aside = links.aside(maxOf(most, 1))
        try {
            aside.writeString(text, charset)
            aside.resetForRead()
            write(aside)
        } finally {
            links.giveBack(aside)
        }
    }

    private companion object {
        const val PAST_MOST = 1 shl 30
    }
}
