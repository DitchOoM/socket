package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.HandClock
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A factory may hand out more memory than it was asked for, with the buffer's limit at the size asked: a pool does, behind a wrapper
 * that sets it. The queue joins small writes into a chunk up to its capacity, so it must not run into that limit.
 */
class StreamOutboxChunkLimitTests {
    /** Twice the memory asked for, its limit at the size asked. */
    private val limited =
        object : BufferFactory by BufferFactory.deterministic() {
            override fun allocate(
                size: ByteCount,
                byteOrder: ByteOrder,
            ): PlatformBuffer {
                val asked = size.inWholeBytes.toInt()
                return BufferFactory.deterministic().allocate((2 * asked).bytes, byteOrder).also { it.setLimit(asked) }
            }
        }

    @Test
    fun smallWritesFillAChunkPastTheLimitItsFactoryGaveIt() {
        val outbox = StreamOutbox(TestOutboxHost(limited), QuicStreamId(0L), SenderGate(HandClock().clocks()))
        val payload =
            BufferFactory.deterministic().allocate(WRITE.bytes).apply {
                repeat(WRITE) { writeByte(it.toByte()) }
                resetForRead()
            }
        repeat(WRITES) { assertEquals<Queued>(Queued.All, outbox.queue(payload, 0, WriteEnd.More)) }
        assertEquals((WRITE * WRITES).toLong(), outbox.queuedEver())
        outbox.resetHere()
        payload.freeIfNeeded()
    }

    private companion object {
        const val WRITE = 64
        const val WRITES = 300
    }
}
