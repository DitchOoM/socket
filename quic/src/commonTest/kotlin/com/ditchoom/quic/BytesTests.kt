package com.ditchoom.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ManagedMemoryAccess
import com.ditchoom.buffer.NativeMemoryAccess
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** [Bytes] copies a buffer's remaining bytes and leaves the buffer as it was, from and into any memory. */
class BytesTests {
    @Test
    fun aDefaultBufferIsCopiedIntoADefaultBufferUnmoved() = copiedUnmoved(BufferFactory.Default, BufferFactory.Default)

    @Test
    fun aHeapBufferIsCopiedIntoAHeapBufferUnmoved() = copiedUnmoved(BufferFactory.managed(), BufferFactory.managed())

    @Test
    fun aHeapBufferIsCopiedIntoADefaultBufferUnmoved() = copiedUnmoved(BufferFactory.managed(), BufferFactory.Default)

    @Test
    fun aDefaultBufferIsCopiedIntoAHeapBufferUnmoved() = copiedUnmoved(BufferFactory.Default, BufferFactory.managed())

    @Test
    fun aBufferWithNeitherAddressNorArrayIsCopiedIntoADefaultBufferNeverMoved() = neverMoved(::Watched, BufferFactory.Default)

    @Test
    fun aBufferWithNeitherAddressNorArrayIsCopiedIntoAHeapBufferNeverMoved() = neverMoved(::Watched, BufferFactory.managed())

    @Test
    fun aHeapArrayWithoutAnAddressIsCopiedIntoADefaultBufferNeverMoved() = neverMoved(::WatchedArray, BufferFactory.Default)

    @Test
    fun aHeapArrayWithoutAnAddressIsCopiedIntoAHeapBufferNeverMoved() = neverMoved(::WatchedArray, BufferFactory.managed())

    @Test
    fun itsSizeIsExactlyTheRemainingBytes() {
        val source = window(BufferFactory.Default)
        assertEquals(WireSize.exact((LIMIT - START).bytes), Bytes.wireSize(source, EncodeContext.Empty))
        assertEquals(LIMIT - START, Bytes.sizeHint(source, EncodeContext.Empty))
    }

    @Test
    fun anEmptyBufferWritesNothing() {
        val source = BufferFactory.Default.allocate(0.bytes).also { it.resetForRead() }
        val into = BufferFactory.Default.allocate(1.bytes)
        Bytes.encode(into, source, EncodeContext.Empty)
        assertEquals(0, into.position())
    }

    /**
     * A writer whose memory says it holds fewer bytes than its limit allows must still keep every byte it is given: the
     * old copy skipped the whole range, yet moved the position past it, when the range ran past the memory's size.
     */
    @Test
    fun aRangePastTheMemorySizeIsStillWrittenInFull() {
        val source = window(BufferFactory.Default)
        val inner = BufferFactory.Default.allocate(SIZE.bytes)
        val into = ShortMemoryWriter(inner, nativeSizeOf = 4)
        Bytes.encode(into, source, EncodeContext.Empty)
        assertEquals(LIMIT - START, inner.position(), "the writer moved past the range")
        for (i in 0 until LIMIT - START) assertEquals((START + i).toByte(), inner[i], "byte $i of the range")
    }

    /** [inner] seen as memory of [nativeSizeOf] bytes though its limit is further, as a writer that counts what it cannot hold is. */
    private class ShortMemoryWriter(
        private val inner: PlatformBuffer,
        nativeSizeOf: Int,
    ) : WriteBuffer by inner,
        NativeMemoryAccess {
        override val nativeAddress: Long = inner.nativeMemoryAccess?.nativeAddress ?: 0L
        override val nativeSize: Long = nativeSizeOf.toLong()
    }

    private fun copiedUnmoved(
        from: BufferFactory,
        to: BufferFactory,
    ) {
        val source = window(from)
        val into = to.allocate(SIZE.bytes)
        into.writeByte(AHEAD)
        Bytes.encode(into, source, EncodeContext.Empty)
        assertWindowCopied(source, into, ahead = 1)
    }

    /** Not even moved and put back: the copy writes neither the position nor the limit of a buffer without an address. */
    private fun neverMoved(
        watch: (PlatformBuffer) -> Watched,
        to: BufferFactory,
    ) {
        val source = watch(window(BufferFactory.managed()))
        assertNull(source.nativeMemoryAccess, "the source has no address")
        val into = to.allocate(SIZE.bytes)
        Bytes.encode(into, source, EncodeContext.Empty)
        assertEquals(0, source.moves, "writes to the source's position or limit")
        assertWindowCopied(source, into)
    }

    private fun assertWindowCopied(
        source: ReadBuffer,
        into: PlatformBuffer,
        ahead: Int = 0,
    ) {
        assertEquals(START, source.position(), "the source's position stays")
        assertEquals(LIMIT, source.limit(), "the source's limit stays")
        assertEquals(ahead + LIMIT - START, into.position(), "the destination moved past the bytes")
        for (i in START until LIMIT) assertEquals(i.toByte(), into[ahead + i - START], "byte $i")
    }

    /** A buffer of [SIZE] bytes whose remaining window is [START] until [LIMIT]. */
    private fun window(factory: BufferFactory): PlatformBuffer =
        factory.allocate(SIZE.bytes).apply {
            repeat(SIZE) { writeByte(it.toByte()) }
            position(START)
            setLimit(LIMIT)
        }

    /** A buffer seen through [ReadBuffer] alone, so with neither address nor array, that counts every move. */
    private open class Watched(
        private val inner: PlatformBuffer,
    ) : ReadBuffer by inner {
        var moves = 0

        override fun position(newPosition: Int) {
            moves++
            inner.position(newPosition)
        }

        override fun setLimit(limit: Int) {
            moves++
            inner.setLimit(limit)
        }
    }

    /** [Watched] that shows its heap array, as a JVM heap buffer or a JS typed array does, and still no address. */
    private class WatchedArray(
        inner: PlatformBuffer,
    ) : Watched(inner),
        ManagedMemoryAccess by checkNotNull(inner.managedMemoryAccess)

    private companion object {
        const val SIZE = 64
        const val START = 7
        const val LIMIT = 40
        const val AHEAD: Byte = 99
    }
}
