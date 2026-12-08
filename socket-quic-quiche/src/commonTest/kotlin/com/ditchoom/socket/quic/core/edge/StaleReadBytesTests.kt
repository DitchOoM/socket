package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pool memory moves between connections unzeroed. What a reader may see of it (a lent view whose limit its holder raises
 * past the bytes lent) is zeros where this connection wrote nothing, whatever the last connection to hold it left.
 */
class StaleReadBytesTests {
    /** A factory whose every buffer was filled by someone else, as a pool's is. */
    private class DirtyFactory : BufferFactory {
        override fun allocate(
            size: Int,
            byteOrder: ByteOrder,
        ): PlatformBuffer =
            BufferFactory.Default.allocate(size, byteOrder).apply {
                repeat(capacity) { writeByte(0x5A) }
                resetForWrite()
            }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = BufferFactory.Default.wrap(array, byteOrder)
    }

    private fun leaked(buffer: PlatformBuffer): Int {
        buffer.setLimit(buffer.capacity)
        buffer.position(0)
        var count = 0
        while (buffer.hasRemaining()) if (buffer.readByte() != 0.toByte()) count++
        return count
    }

    @Test
    fun aConnectionsIdleReadBufferShowsNothingAnotherConnectionLeft() {
        val answer = IdleRead().take(LentBytes.ROOM, DirtyFactory())
        assertEquals(0, leaked(answer.buffer), "bytes of another connection in front of a reader")
    }
}
