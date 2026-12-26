package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.NativeMemoryAccess
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.stream.SendBook
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.HandClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

/**
 * The chunk a write copies its bytes into is the sender's until the queue has it: a copy that throws (here the chunk's position cannot be
 * moved past the bytes) gives the chunk back to the factory that made it, so a failed write leaks nothing.
 */
class OutboxCopyThrowsTests {
    private val tracked = TrackedFactory()

    /**
     * Every chunk is the tracked factory's own, except that moving its position past the bytes just copied in throws: the
     * copy of the caller's bytes fails after the chunk was made and before the queue has it.
     */
    private val failing =
        object : BufferFactory by tracked {
            override fun allocate(
                size: ByteCount,
                byteOrder: ByteOrder,
            ): PlatformBuffer = Failing(tracked.allocate(size, byteOrder))
        }

    @OptIn(InternalBufferApi::class)
    private class Failing(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner,
        NativeMemoryAccess,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = inner

        override val nativeAddress: Long get() = inner.nativeMemoryAccess!!.nativeAddress
        override val nativeSize: Long get() = inner.nativeMemoryAccess!!.nativeSize

        override fun freeNativeMemory() = inner.freeNativeMemory()

        override fun position(newPosition: Int) {
            if (newPosition > 0) throw IllegalStateException("planted after the copy")
            inner.position(newPosition)
        }
    }

    private val host =
        object : OutboxHost {
            override val sentInline = InlineRun()
            override val bufferFactory: BufferFactory get() = failing

            override val book = SendBook()

            override fun closePoint(): ClosePoint = ClosePoint.Before

            override fun end(): EdgeEnd = EdgeEnd.Open

            override fun handToLoop(work: ConnWork) = Unit
        }

    @Test
    fun aWriteWhoseCopyThrowsGivesTheChunkBack() {
        val outbox = StreamOutbox(host, QuicStreamId(0L), SenderGate(HandClock().clocks()))
        assertFails { outbox.queue(BufferFactory.deterministic().allocate(64.bytes).apply { writeBytes64() }, 0, WriteEnd.More) }
        assertEquals(0, tracked.live(), "the chunk the failed copy was made into went back to its factory")
    }

    private fun PlatformBuffer.writeBytes64() {
        repeat(64) { writeByte(1) }
        resetForRead()
    }
}
