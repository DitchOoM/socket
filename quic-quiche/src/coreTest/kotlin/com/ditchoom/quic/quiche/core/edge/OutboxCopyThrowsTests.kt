package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

/**
 * The chunk a write copies its bytes into is the sender's until the queue has it: a copy that throws (here the factory hands
 * out a chunk too small for the bytes) gives the chunk back to the factory that made it, so a failed write leaks nothing.
 */
class OutboxCopyThrowsTests {
    private val tracked = TrackedFactory()

    /** Makes every chunk four bytes, whatever was asked, so copying the caller's bytes into it throws. */
    private val tooSmall =
        object : BufferFactory by tracked {
            override fun allocate(
                size: ByteCount,
                byteOrder: ByteOrder,
            ): PlatformBuffer = tracked.allocate(SMALL.bytes, byteOrder)
        }

    private val host =
        object : OutboxHost {
            override val bufferFactory: BufferFactory get() = tooSmall

            override fun end(): EdgeEnd = EdgeEnd.Open

            override fun handToLoop(work: ConnWork) = Unit
        }

    @Test
    fun aWriteWhoseCopyThrowsGivesTheChunkBack() {
        val outbox = StreamOutbox(host, QuicStreamId(0L), SenderGate())
        assertFails { outbox.queue(BufferFactory.deterministic().allocate(64.bytes).apply { writeBytes64() }, 0, WriteEnd.More) }
        assertEquals(0, tracked.live(), "the chunk the failed copy was made into went back to its factory")
    }

    private fun PlatformBuffer.writeBytes64() {
        repeat(64) { writeByte(1) }
        resetForRead()
    }

    private companion object {
        const val SMALL = 4
    }
}
