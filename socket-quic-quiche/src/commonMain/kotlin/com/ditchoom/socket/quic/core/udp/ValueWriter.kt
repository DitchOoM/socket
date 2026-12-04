package com.ditchoom.socket.quic.core.udp

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.socket.quic.core.observe.CallerSide

/** A send queue's writer for values: not made until its first value, then the one writer of its scheme for every value after. */
internal sealed interface ValueWriter {
    data object Unmade : ValueWriter
}

/** Where a value's chain starts: in the rest of the queue's open chunk, or in a fresh chunk. */
internal enum class ChainStart { InOpen, Fresh }

/**
 * The [WriteBuffer] a caller's encoder writes one stream value through, over a chain of chunks: the rest of the queue's
 * open chunk ([beginIn]) or a fresh one ([beginFresh]), then a fresh pool chunk each time the chain fills. No chunk is
 * grown or copied. Positions are the value's own, from zero, and a seek may go back into any chunk of the chain, so a
 * length patched in after the body lands in place. A primitive, a byte run or a UTF-8 sequence that straddles two chunks
 * is written across them byte by byte. Past [most] bytes nothing more is kept, only counted, so a value too large is
 * known by [needed] with no exception thrown. Nothing written here is the loop's until the queue publishes the chain.
 */
@CallerSide
internal abstract class ChainWriter(
    private val most: Int,
) : WriteBuffer,
    ValueWriter {
    /** Pool memory of at least [size] bytes, ready to be written from zero. */
    protected abstract fun fresh(size: Int): PlatformBuffer

    /** Memory [fresh] gave goes back to the pool. */
    protected abstract fun release(chunk: PlatformBuffer)

    private val chunks = ArrayList<PlatformBuffer>(LINKS)

    /** Where in its chunk each link starts. */
    private var starts = IntArray(LINKS)

    /** The value position each link starts at; the entry after the last link is the chain's end. */
    private var bases = IntArray(LINKS + 1)
    private var start = ChainStart.Fresh
    private var hint = 0
    private var at = 0
    private var reach = 0

    // The link the last write went to.
    private lateinit var linkChunk: PlatformBuffer
    private var linkStart = 0
    private var linkBase = 0
    private var linkEnd = 0

    private val window = TextWindow()

    /** Starts a value in [room] bytes of the open chunk [open] from [from]; [hint] sizes the fresh chunks after it. */
    fun beginIn(
        open: PlatformBuffer,
        from: Int,
        room: Int,
        hint: Int,
    ) {
        restart(ChainStart.InOpen, hint)
        link(open, from, minOf(room, most))
    }

    /** Starts a value in a fresh chunk sized by [hint]. */
    fun beginFresh(hint: Int) {
        restart(ChainStart.Fresh, hint)
        val chunk = fresh(hint.coerceIn(1, most))
        link(chunk, 0, minOf(chunk.limit(), most))
    }

    private fun restart(
        from: ChainStart,
        hint: Int,
    ) {
        chunks.clear()
        start = from
        this.hint = hint
        at = 0
        reach = 0
        bases[0] = 0
    }

    /** The bytes the value needs: where the encoder left the position, or the furthest any write reached. */
    fun needed(): Int = maxOf(reach, at)

    fun startedIn(): ChainStart = start

    fun links(): Int = chunks.size

    fun chunkOf(link: Int): PlatformBuffer = chunks[link]

    /** Where in its chunk [link] starts. */
    fun startOf(link: Int): Int = starts[link]

    /** The bytes of a value of [needed] bytes that [link] holds. */
    fun bytesIn(
        link: Int,
        needed: Int,
    ): Int = (needed - bases[link]).coerceIn(0, bases[link + 1] - bases[link])

    /** The fresh links holding bytes of a value of [needed] bytes: each takes a slot of the queue. */
    fun freshHolding(needed: Int): Int {
        var held = 0
        for (link in firstFresh() until chunks.size) if (bytesIn(link, needed) > 0) held++
        return held
    }

    /** The value is dropped: the fresh chunks go back and the open chunk's position is where the value started. */
    fun abandon() {
        for (link in firstFresh() until chunks.size) release(chunks[link])
        when (start) {
            ChainStart.InOpen -> if (chunks.isNotEmpty()) chunks[0].position(starts[0])
            ChainStart.Fresh -> Unit
        }
        chunks.clear()
    }

    /** The chunks are the queue's now. */
    fun handedOn() = chunks.clear()

    private fun firstFresh(): Int =
        when (start) {
            ChainStart.InOpen -> 1
            ChainStart.Fresh -> 0
        }

    private fun link(
        chunk: PlatformBuffer,
        from: Int,
        room: Int,
    ) {
        val link = chunks.size
        if (link == starts.size) {
            starts = starts.copyOf(link * 2)
            bases = bases.copyOf(link * 2 + 1)
        }
        chunks.add(chunk)
        starts[link] = from
        bases[link + 1] = bases[link] + room
        aimAt(link)
    }

    private fun aimAt(link: Int) {
        linkChunk = chunks[link]
        linkStart = starts[link]
        linkBase = bases[link]
        linkEnd = bases[link + 1]
    }

    /** Aims at the link holding value position [index], adding fresh links up to it: [Placement.Counted] past [most]. */
    private fun locate(index: Int): Placement {
        if (index in linkBase until linkEnd) return Placement.Kept
        if (index >= most) return Placement.Counted
        if (index < bases[chunks.size]) {
            var link = 0
            while (index >= bases[link + 1]) link++
            aimAt(link)
            return Placement.Kept
        }
        while (index >= bases[chunks.size]) {
            val end = bases[chunks.size]
            // Each fresh chunk at least doubles the chain, so a value up to [most] takes few slots, none of them copied.
            val chunk = fresh(maxOf(hint - end, end).coerceIn(1, most - end))
            link(chunk, 0, minOf(chunk.limit(), most - end))
        }
        return Placement.Kept
    }

    /** Whether [length] bytes from the position all land in one link, which is then aimed at. */
    private fun inOneLink(length: Int): Boolean = locate(at) == Placement.Kept && at + length <= linkEnd

    private fun moved(length: Int) {
        at += length
        if (at > reach) reach = at
    }

    private fun putAt(
        index: Int,
        byte: Byte,
    ) {
        when (locate(index)) {
            Placement.Kept -> linkChunk[linkStart + index - linkBase] = byte
            Placement.Counted -> Unit
        }
    }

    /** The slow path: [length] bytes of [value] in [order], each placed on its own. */
    private fun spread(
        value: Long,
        length: Int,
        order: ByteOrder,
    ) {
        for (k in 0 until length) {
            val shift =
                when (order) {
                    ByteOrder.BIG_ENDIAN -> (length - 1 - k) * Byte.SIZE_BITS
                    ByteOrder.LITTLE_ENDIAN -> k * Byte.SIZE_BITS
                }
            putAt(at + k, (value shr shift).toByte())
        }
        moved(length)
    }

    private fun aimed(): PlatformBuffer = linkChunk.also { it.position(linkStart + at - linkBase) }

    override val byteOrder: ByteOrder get() = linkChunk.byteOrder

    override fun position(): Int = at

    override fun position(newPosition: Int) {
        at = newPosition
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
            if (locate(at) == Placement.Counted) {
                moved(length - done)
                return this
            }
            val piece = minOf(length - done, linkEnd - at)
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
        var done = 0
        while (done < length) {
            if (locate(at) == Placement.Counted) {
                buffer.position(buffer.limit())
                moved(length - done)
                return
            }
            val piece = minOf(length - done, linkEnd - at)
            copyPiece(buffer, piece)
            moved(piece)
            done += piece
        }
    }

    /** [length] bytes of [from] into the aimed link at the position, moving [from] past them. */
    private fun copyPiece(
        from: ReadBuffer,
        length: Int,
    ) {
        val into = linkStart + at - linkBase
        val chunk = linkChunk
        NativeBytes.addressing(
            chunk,
            at = { address -> NativeBytes.copyBufferOwned(from, length, chunk, address + into) },
            notAddressable = {
                val first = from.position()
                for (i in 0 until length) chunk[into + i] = from[first + i]
            },
        )
        from.position(from.position() + length)
    }

    /**
     * UTF-8 goes straight into a link while it fits there; the one sequence that straddles two links is encoded here
     * and placed byte by byte. Another charset is written whole when its most bytes fit the link, else encoded into
     * pool memory first and copied across.
     */
    override fun writeString(
        text: CharSequence,
        charset: Charset,
    ): WriteBuffer {
        if (charset != Charset.UTF8) return writeEncoded(text, charset)
        var from = 0
        while (from < text.length) {
            if (locate(at) == Placement.Counted) {
                moved(utf8Bytes(text, from))
                return this
            }
            val room = linkEnd - at
            val to = if ((text.length - from) * UTF8_MOST_PER_CHAR <= room) text.length else utf8Fitting(text, from, room)
            from =
                if (to > from) {
                    val chunk = aimed()
                    val was = chunk.position()
                    window.over(text, from, to)
                    // A platform may write fewer than counted (a lone surrogate): the position is where the run ended.
                    chunk.writeString(window, Charset.UTF8)
                    moved(chunk.position() - was)
                    to
                } else {
                    straddled(text, from)
                }
        }
        return this
    }

    /** The sequence at [index] of [text], which does not fit the link's rest, placed byte by byte; answers the index after it. */
    private fun straddled(
        text: CharSequence,
        index: Int,
    ): Int {
        val c = text[index].code
        return when {
            c < UTF8_THREE -> {
                spread((UTF8_LEAD_2 or (c ushr 6)).toLong() shl 8 or utf8Tail(c), 2, ByteOrder.BIG_ENDIAN)
                index + 1
            }
            c !in SURROGATES -> {
                val bytes = (UTF8_LEAD_3 or (c ushr 12)).toLong() shl 16 or (utf8Tail(c ushr 6) shl 8) or utf8Tail(c)
                spread(bytes, 3, ByteOrder.BIG_ENDIAN)
                index + 1
            }
            c < LOW_SURROGATE && index + 1 < text.length && text[index + 1].isLowSurrogate() -> {
                val point = SUPPLEMENTARY + ((c - SURROGATES.first) shl 10) + (text[index + 1].code - LOW_SURROGATE)
                val bytes =
                    (UTF8_LEAD_4 or (point ushr 18)).toLong() shl 24 or (utf8Tail(point ushr 12) shl 16) or
                        (utf8Tail(point ushr 6) shl 8) or utf8Tail(point)
                spread(bytes, 4, ByteOrder.BIG_ENDIAN)
                index + 2
            }
            else -> {
                // A lone surrogate: whatever the platform writes for it (or throws), through pool memory.
                window.over(text, index, index + 1)
                copiedThroughPool(window, Charset.UTF8, UTF8_MOST_PER_CHAR)
                index + 1
            }
        }
    }

    private fun writeEncoded(
        text: CharSequence,
        charset: Charset,
    ): WriteBuffer {
        val most = (text.length * charset.maxBytesPerChar).toInt()
        when {
            locate(at) == Placement.Counted -> moved(most)
            at + most <= linkEnd -> {
                val chunk = aimed()
                val was = chunk.position()
                chunk.writeString(text, charset)
                moved(chunk.position() - was)
            }
            else -> copiedThroughPool(text, charset, most)
        }
        return this
    }

    /** Encodes [text] into pool memory of [most] bytes, then copies what it took across the links. */
    private fun copiedThroughPool(
        text: CharSequence,
        charset: Charset,
        most: Int,
    ) {
        val scratch = fresh(maxOf(most, 1))
        try {
            scratch.writeString(text, charset)
            scratch.resetForRead()
            write(scratch)
        } finally {
            release(scratch)
        }
    }

    private enum class Placement { Kept, Counted }

    /** [text]'s chars from `from` until `to`, as one sequence a platform writes without a copy; one per writer, re-aimed. */
    private class TextWindow : CharSequence {
        private var text: CharSequence = ""
        private var from = 0
        private var to = 0

        fun over(
            text: CharSequence,
            from: Int,
            to: Int,
        ) {
            this.text = text
            this.from = from
            this.to = to
        }

        override val length: Int get() = to - from

        override fun get(index: Int): Char = text[from + index]

        override fun subSequence(
            startIndex: Int,
            endIndex: Int,
        ): CharSequence = text.subSequence(from + startIndex, from + endIndex)

        override fun toString(): String = text.subSequence(from, to).toString()
    }

    private companion object {
        /** Links a chain starts with room for; a 1 MiB value of chunks that each double the chain needs about seven. */
        const val LINKS = 8
        const val PAST_MOST = 1 shl 30
        const val UTF8_MOST_PER_CHAR = 3
        const val UTF8_THREE = 0x800
        const val UTF8_LEAD_2 = 0xC0
        const val UTF8_LEAD_3 = 0xE0
        const val UTF8_LEAD_4 = 0xF0
        const val LOW_SURROGATE = 0xDC00
        const val SUPPLEMENTARY = 0x10000
        val SURROGATES = 0xD800..0xDFFF

        /** A UTF-8 continuation byte carrying the low six bits of [bits]. */
        fun utf8Tail(bits: Int): Long = (0x80 or (bits and 0x3F)).toLong()
    }
}

/** The index after the longest run of [text] from [from] whose UTF-8 fits [room] bytes, a lone surrogate counted as three. */
internal fun utf8Fitting(
    text: CharSequence,
    from: Int,
    room: Int,
): Int {
    var bytes = 0
    var i = from
    while (i < text.length) {
        val c = text[i]
        val pair = c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()
        val length =
            when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                pair -> 4
                else -> 3
            }
        if (bytes + length > room) return i
        bytes += length
        i += if (pair) 2 else 1
    }
    return i
}
