package com.ditchoom.socket.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Buffers the library reuses (staging for a value's bytes, receive chunks) hold what an earlier user left. A value an
 * encoder skips bytes of must go out with zeros there, and a reader that raises a lent view's limit must meet zeros.
 */
class StaleBytesTests {
    private val stale = 0x5A.toByte()

    /** The staging pool holds a buffer another link filled with [stale]. */
    private fun dirtied() {
        val buffer = Staging.take(1_000)
        repeat(buffer.capacity) { buffer.writeByte(stale) }
        Staging.giveBack(buffer)
    }

    private fun bytes(buffer: ReadBuffer): List<Byte> = List(buffer.remaining()) { buffer.readByte() }

    /** Writes `1`, skips [skip] bytes by a seek, then writes `2`; its size is [wire]. */
    private class Skipping(
        private val skip: Int,
        private val wire: WireSize,
    ) : Encoder<Unit> {
        override fun encode(
            buffer: WriteBuffer,
            value: Unit,
            context: EncodeContext,
        ) {
            buffer.writeByte(1)
            buffer.position(buffer.position() + skip)
            buffer.writeByte(2)
        }

        override fun wireSize(
            value: Unit,
            context: EncodeContext,
        ): WireSize = wire
    }

    /** Writes a byte at an absolute index past the position, then one at the position. */
    private object SetsPast : Encoder<Unit> {
        override fun encode(
            buffer: WriteBuffer,
            value: Unit,
            context: EncodeContext,
        ) {
            buffer.writeByte(1)
            buffer.set(6, 9.toByte())
            buffer.position(7)
        }
    }

    @Test
    fun aSeekForwardIsSentAsZerosWithAnExactSize() {
        dirtied()
        val sent = Staging.encoded(Unit, Skipping(8, WireSize.exact(10)))
        assertEquals(listOf<Byte>(1, 0, 0, 0, 0, 0, 0, 0, 0, 2), bytes(sent))
        Staging.giveBack(sent)
    }

    @Test
    fun aSeekForwardIsSentAsZerosWithAnUnknownSize() {
        dirtied()
        val sent = Staging.encoded(Unit, Skipping(8, WireSize.Unknown))
        assertEquals(listOf<Byte>(1, 0, 0, 0, 0, 0, 0, 0, 0, 2), bytes(sent))
        Staging.giveBack(sent)
    }

    @Test
    fun aSeekBeyondTheFirstGuessIsSentAsZeros() {
        dirtied()
        val sent = Staging.encoded(Unit, Skipping(9_000, WireSize.Unknown))
        assertEquals(listOf<Byte>(1) + List(9_000) { 0.toByte() } + 2.toByte(), bytes(sent))
        Staging.giveBack(sent)
    }

    @Test
    fun aByteSetPastThePositionIsSentWithZerosBetween() {
        dirtied()
        val sent = Staging.encoded(Unit, SetsPast)
        assertEquals(listOf<Byte>(1, 0, 0, 0, 0, 0, 9), bytes(sent))
        Staging.giveBack(sent)
    }

    @Test
    fun aReceiveChunkShowsNothingAnotherLinkLeft() {
        val dirty =
            object : BufferFactory {
                override fun allocate(
                    size: Int,
                    byteOrder: ByteOrder,
                ): PlatformBuffer =
                    BufferFactory.Default.allocate(size, byteOrder).apply {
                        repeat(capacity) { writeByte(stale) }
                        resetForWrite()
                    }

                override fun wrap(
                    array: ByteArray,
                    byteOrder: ByteOrder,
                ): PlatformBuffer = BufferFactory.Default.wrap(array, byteOrder)
            }
        val chunk = FactoryChunkMemory(dirty).allocate(4_096)
        chunk.setLimit(chunk.capacity)
        chunk.position(0)
        var leaked = 0
        while (chunk.hasRemaining()) if (chunk.readByte() != 0.toByte()) leaked++
        assertEquals(0, leaked, "bytes of another link in a receive chunk")
    }
}
