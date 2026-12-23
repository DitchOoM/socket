package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The loop hands quiche a raw address and a length from a send queue's counts, and quiche copies that many bytes from
 * the chunk's memory. Counts that run past the chunk raise [SendPastChunkEnd] from [SendChunks.waiting], before any
 * native code reads the memory past the chunk's end.
 */
class SendChunksBoundsTests {
    private class Chunks : SendChunks() {
        override fun over(
            taken: Long,
            left: Long,
        ) = Unit

        override fun refused(left: Long) = Unit

        override fun free(chunk: ReadBuffer) = Unit

        override fun addressOf(chunk: ReadBuffer): Long = 0L
    }

    @Test
    fun anOpenChunkCountedPastItsCapacityRaisesBeforeItsBytesAreHandedOn() {
        val chunks = Chunks()
        val chunk = BufferFactory.managed().allocate(CAPACITY.bytes)
        chunk.position(CAPACITY)
        chunks.publishCopy(chunk, CAPACITY + PAST)
        val past = assertFailsWith<SendPastChunkEnd> { chunks.waiting() }
        assertEquals(CAPACITY + PAST, past.length.toInt())
        assertEquals(CAPACITY, past.bound)
        assertEquals(0L, past.from)
    }

    @Test
    fun aChunkCountedWithinItsBytesAnswersThemAll() {
        val chunks = Chunks()
        val chunk = BufferFactory.managed().allocate(CAPACITY.bytes)
        chunk.position(BYTES)
        chunks.publishCopy(chunk, BYTES)
        assertEquals(BYTES, chunks.waiting())
        chunks.took(BYTES - 1)
        assertEquals(1, chunks.waiting())
    }

    private companion object {
        const val CAPACITY = 16_384
        const val BYTES = 4_096
        const val PAST = 4_096
    }
}
