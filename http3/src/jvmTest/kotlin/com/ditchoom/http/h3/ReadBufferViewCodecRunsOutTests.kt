package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import kotlin.test.Test
import kotlin.test.assertEquals

/** A payload the codec decodes is a view nobody frees: it must not hold the run of the buffer it came from out of its pool. */
class ReadBufferViewCodecRunsOutTests {
    private val pool =
        BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 8, defaultBufferSize = 64.bytes, factory = BufferFactory.Default)

    @Test
    fun aDecodedPayloadOfPooledBytesLeavesNoRunOut() {
        val run = pool.allocate(64.bytes)
        for (i in 0 until 32) run.writeByte(i.toByte())
        run.resetForRead()
        run.position(2)
        val payload = ReadBufferViewCodec.decode(run, DecodeContext.Empty)
        assertEquals(30, payload.remaining())
        assertEquals(2.toByte(), payload.readByte(), "the payload starts where the buffer was")
        assertEquals(32, run.position(), "the buffer's position moved past the payload")
        run.freeNativeMemory()
        val stats = pool.stats()
        assertEquals(0L, stats.poolMisses - stats.currentPoolSize, "a decoded payload left the run out")
    }
}
