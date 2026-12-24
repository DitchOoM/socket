package com.ditchoom.io.chunk

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.readBytes
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.stream.UnscopedPeekApi
import com.ditchoom.buffer.unwrapFully

/** The bytes a receive holds, as the [StreamProcessor] a [com.ditchoom.buffer.codec.FrameDetector] peeks; reads move [bytes]. */
internal class HeldBytes(
    private var bytes: ReadBuffer,
) : StreamProcessor {
    /** Looks at [other] from now on, so one view serves every frame a stream holds. */
    fun rebind(other: ReadBuffer) {
        bytes = other
    }

    // Frame detection only peeks: a receive's held bytes take no more through the detector.
    override fun append(segments: ByteSegments) = Unit

    override fun available(): Int = bytes.remaining()

    override fun peekByte(offset: Int): Byte = bytes[bytes.position() + offset]

    override fun peekShort(offset: Int): Short = bytes.getShort(bytes.position() + offset)

    override fun peekInt(offset: Int): Int = bytes.getInt(bytes.position() + offset)

    override fun peekLong(offset: Int): Long = bytes.getLong(bytes.position() + offset)

    override fun <T> peekBufferScoped(
        offset: Int,
        maxBytes: Int,
        block: ReadBuffer.() -> T,
    ): T = seen(offset, maxBytes).block()

    @UnscopedPeekApi
    override fun peekBuffer(
        offset: Int,
        maxBytes: Int,
    ): ReadBuffer = seen(offset, maxBytes)

    private fun seen(
        offset: Int,
        maxBytes: Int,
    ): ReadBuffer {
        val at = offset.coerceIn(0, bytes.remaining())
        return storage().slice(bytes.position() + at, minOf(maxBytes, bytes.remaining() - at))
    }

    override fun peekMismatch(pattern: ReadBuffer): Int {
        val size = pattern.remaining()
        val common = minOf(size, available())
        for (i in 0 until common) if (peekByte(i) != pattern[pattern.position() + i]) return i
        return if (available() < size) available() else MATCHED
    }

    override fun peekMatches(pattern: ReadBuffer): Boolean = peekMismatch(pattern) == MATCHED

    override fun readByte(): Byte = bytes.readByte()

    override fun readUnsignedByte(): Int = bytes.readByte().toInt() and BYTE_MASK

    override fun readShort(): Short = bytes.readShort()

    override fun readInt(): Int = bytes.readInt()

    override fun readLong(): Long = bytes.readLong()

    // A slice of the storage itself, as the lent view's: a pool's own slice holds the run out of its pool until freed, and
    // nothing frees what a detector peeked or what this answers, which the framework never gives back to the pool.
    override fun readBuffer(size: Int): ReadBuffer = taken(size)

    private fun storage(): ReadBuffer = bytes.unwrapFully()

    private fun taken(size: Int): ReadBuffer {
        val at = bytes.position()
        val view = storage().slice(at, size)
        bytes.position(at + size)
        return view
    }

    // A run over the held bytes themselves, no copy; its close frees the slice (a no-op unless the bytes are pooled).
    @OptIn(InternalBufferApi::class)
    override fun readSegments(size: Int): ByteSegments = byteSegmentsOfChunk(bytes.readBytes(size))

    override fun <T> readBufferScoped(
        size: Int,
        block: ReadBuffer.() -> T,
    ): T = taken(size).block()

    override fun skip(count: Int) = bytes.position(bytes.position() + count)

    override fun release() = Unit

    private companion object {
        /** What the framework's [StreamProcessor.peekMismatch] answers when the pattern matches: no index. */
        const val MATCHED = -(1)
        const val BYTE_MASK = 0xFF
    }
}
