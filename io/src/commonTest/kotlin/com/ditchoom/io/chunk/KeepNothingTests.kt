@file:OptIn(InternalIoApi::class, RawPoolApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.RawPoolApi
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.io.InternalIoApi
import kotlin.test.Test
import kotlin.test.assertEquals

class KeepNothingTests {
    @Test
    fun aPoolWhoseOwnerEndedIsEmptyAndItsBufferThatIsOutIsNotWaitedFor() {
        val pool = BufferPool(ThreadingMode.MultiThreaded, factory = BufferFactory.managed())
        val out = pool.acquireRaw(1.bytes)
        List(4) { pool.acquireRaw(1.bytes) }.forEach { pool.releaseRaw(it) }
        pool.keepNothing()
        assertEquals(0, pool.stats().currentPoolSize)
        pool.releaseRaw(out)
        pool.keepNothing()
        assertEquals(0, pool.stats().currentPoolSize)
    }

    /** Runs of it are out with others all the time, and the slab they are of keeps the rest of its runs: waiting for it to be empty never ended. */
    @Test
    fun theProcessesPoolIsTrimmedOnceWhileOthersUseIt() {
        val others = BufferPool.io.acquireRaw(1.bytes)
        try {
            BufferPool.io.keepNothing()
        } finally {
            BufferPool.io.releaseRaw(others)
        }
    }
}
