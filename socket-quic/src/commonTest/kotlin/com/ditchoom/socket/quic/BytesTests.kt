package com.ditchoom.socket.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import kotlin.test.Test
import kotlin.test.assertEquals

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
    fun aBufferWithNeitherAddressNorArrayIsCopiedUnmoved() {
        val source = Indexed(window(BufferFactory.managed()))
        val into = BufferFactory.Default.allocate(SIZE)
        Bytes.encode(into, source, EncodeContext.Empty)
        assertWindowCopied(source, into)
    }

    @Test
    fun itsSizeIsExactlyTheRemainingBytes() {
        val source = window(BufferFactory.Default)
        assertEquals(WireSize.Exact(LIMIT - START), Bytes.wireSize(source, EncodeContext.Empty))
        assertEquals(LIMIT - START, Bytes.sizeHint(source, EncodeContext.Empty))
    }

    @Test
    fun anEmptyBufferWritesNothing() {
        val source = BufferFactory.Default.allocate(0).also { it.resetForRead() }
        val into = BufferFactory.Default.allocate(1)
        Bytes.encode(into, source, EncodeContext.Empty)
        assertEquals(0, into.position())
    }

    private fun copiedUnmoved(
        from: BufferFactory,
        to: BufferFactory,
    ) {
        val source = window(from)
        val into = to.allocate(SIZE)
        into.writeByte(AHEAD)
        Bytes.encode(into, source, EncodeContext.Empty)
        assertWindowCopied(source, into, ahead = 1)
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
        factory.allocate(SIZE).apply {
            repeat(SIZE) { writeByte(it.toByte()) }
            position(START)
            setLimit(LIMIT)
        }

    private class Indexed(
        inner: PlatformBuffer,
    ) : ReadBuffer by inner

    private companion object {
        const val SIZE = 64
        const val START = 7
        const val LIMIT = 40
        const val AHEAD: Byte = 99
    }
}
