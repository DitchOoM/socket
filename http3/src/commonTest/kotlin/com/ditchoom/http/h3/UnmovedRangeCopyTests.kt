package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ManagedMemoryAccess
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A range of a caller's buffer without an address, copied by [WriteBuffer.write] of a range from its heap array or, with neither address
 * nor array, through a view: the range's bytes land at the destination's position and the caller's buffer is never
 * moved, not even moved and put back.
 */
class UnmovedRangeCopyTests {
    @Test
    fun aRangeOfABufferWithNeitherAddressNorArrayIsCopiedUnmovedIntoDefaultMemory() = copiedUnmoved(::Watched, BufferFactory.Default)

    @Test
    fun aRangeOfABufferWithNeitherAddressNorArrayIsCopiedUnmovedIntoHeapMemory() = copiedUnmoved(::Watched, BufferFactory.managed())

    @Test
    fun aRangeOfAHeapArrayIsCopiedUnmovedIntoDefaultMemory() = copiedUnmoved(::WatchedArray, BufferFactory.Default)

    @Test
    fun aRangeOfAHeapArrayIsCopiedUnmovedIntoHeapMemory() = copiedUnmoved(::WatchedArray, BufferFactory.managed())

    @Test
    fun aDataPieceOfABufferWithNeitherAddressNorArrayIsEncodedUnmoved() {
        val source = Watched(callersBuffer())
        val into = BufferFactory.Default.allocate((SIZE + HEADER_ROOM).bytes)
        Http3DataPiece(offset = FROM - START, length = LENGTH).encode(into, source, EncodeContext.Empty)
        assertUnmoved(source)
        val header = into.position() - LENGTH
        for (i in 0 until LENGTH) assertEquals((FROM + i).toByte(), into[header + i], "payload byte $i")
    }

    private fun copiedUnmoved(
        watch: (PlatformBuffer) -> Watched,
        destination: BufferFactory,
    ) {
        val source = watch(callersBuffer())
        assertNull(source.nativeMemoryAccess, "the caller's buffer has no address")
        val into = destination.allocate(SIZE.bytes)
        into.writeByte(AHEAD)
        into.write(source, FROM, LENGTH)
        assertUnmoved(source)
        assertEquals(1 + LENGTH, into.position(), "the destination moved past the range")
        for (i in 0 until LENGTH) assertEquals((FROM + i).toByte(), into[1 + i], "byte ${FROM + i}")
    }

    private fun assertUnmoved(source: Watched) {
        assertEquals(0, source.moves, "writes to the caller's position or limit")
        assertEquals(START, source.position(), "the caller's position")
        assertEquals(LIMIT, source.limit(), "the caller's limit")
    }

    /** [SIZE] bytes, each its own index, whose remaining window is [START] until [LIMIT]. */
    private fun callersBuffer(): PlatformBuffer =
        BufferFactory.managed().allocate(SIZE.bytes).apply {
            repeat(SIZE) { writeByte(it.toByte()) }
            position(START)
            setLimit(LIMIT)
        }

    /** A caller's buffer seen through [ReadBuffer] alone, so neither its address nor its array; counts every move. */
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
        const val START = 5
        const val LIMIT = 50
        const val FROM = 9
        const val LENGTH = 30
        const val HEADER_ROOM = 16
        const val AHEAD: Byte = 99
    }
}
