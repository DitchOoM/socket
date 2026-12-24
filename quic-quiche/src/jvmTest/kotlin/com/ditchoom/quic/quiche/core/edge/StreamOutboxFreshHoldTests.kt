@file:OptIn(InternalBufferApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.HandClock
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A chunk the send queue made for a copy is the sender's until the queue has it: a copy into it that throws gives it back. The
 * chunk's `set` throws here, which is the order that lost it (a chunk made, then the copy, then nothing to publish).
 */
class StreamOutboxFreshHoldTests {
    private class CopyRefused : RuntimeException("the copy into the chunk threw")

    /** A chunk of the pool whose copy-in throws, and which counts its frees. */
    private class RefusingChunk(
        private val inner: PlatformBuffer,
        val frees: AtomicInteger,
    ) : PlatformBuffer by inner,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = inner

        override fun set(
            index: Int,
            from: ReadBuffer,
            offset: Int,
            length: Int,
        ): Unit = throw CopyRefused()

        override fun freeNativeMemory() {
            frees.incrementAndGet()
            inner.freeNativeMemory()
        }
    }

    private class RefusingMemory(
        private val inner: BufferFactory = BufferPool.io,
    ) : BufferFactory by inner {
        val made = ArrayList<AtomicInteger>()

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            val frees = AtomicInteger()
            made += frees
            return RefusingChunk(inner.allocate(size, byteOrder), frees)
        }
    }

    @Test
    fun aCopyThatThrowsIntoAFreshChunkGivesTheChunkBack() {
        val memory = RefusingMemory()
        val outbox = StreamOutbox(TestOutboxHost(bufferFactory = memory), QuicStreamId(0), SenderGate(HandClock().clocks()))
        try {
            val source = BufferFactory.managed().wrap(ByteArray(100) { it.toByte() })
            assertFailsWith<CopyRefused> { outbox.place(source, Bytes, WriteEnd.More) }
            assertEquals(1, memory.made.size, "one chunk was made for the copy")
            assertEquals(1, memory.made.single().get(), "and it was freed once, by the sender that made it")
        } finally {
            outbox.letGo()
        }
    }
}
