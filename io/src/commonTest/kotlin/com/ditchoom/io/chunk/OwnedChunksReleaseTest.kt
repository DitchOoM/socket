@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame

/** The buffers an owned read answers go back through the link's own release, whether given back after a block or kept past it. */
class OwnedChunksReleaseTest {
    @Test
    fun aGivenBackBufferIsReleasedByTheLinkAndOnlyBy() {
        val released = ArrayList<ReadBuffer>()
        val chunks = OwnedChunks({ Outcome.ok(ReadBuffer.EMPTY_BUFFER) }) { released.add(it) }
        val bytes = BufferFactory.Default.allocate(8.bytes)
        chunks.giveBack(bytes)
        assertEquals(1, released.size)
        assertSame(bytes, released.single())
        bytes.freeNativeMemory()
    }

    @Test
    fun aBufferKeptPastItsBlockIsReleasedByTheLinkWhenItsSegmentsClose() {
        val released = ArrayList<ReadBuffer>()
        val chunks = OwnedChunks({ Outcome.ok(ReadBuffer.EMPTY_BUFFER) }) { released.add(it) }
        val bytes = BufferFactory.Default.allocate(8.bytes)
        bytes.writeInt(7)
        bytes.resetForRead()
        val kept = assertNotNull(chunks.handOver(bytes))
        assertEquals(0, released.size)
        kept.close()
        assertEquals(1, released.size)
        assertSame(bytes, released.single())
        bytes.freeNativeMemory()
    }
}
