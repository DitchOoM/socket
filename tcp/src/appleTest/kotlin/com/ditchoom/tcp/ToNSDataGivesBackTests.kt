package com.ditchoom.tcp

import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a write hands Network.framework is a copy: the pooled buffer it was made from is the caller's to give back, and giving it back returns it. */
class ToNSDataGivesBackTests {
    @Test
    fun aPooledBufferWrittenToTheNetworkGoesBackToItsPoolWhenItsOwnerFreesIt() {
        val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, defaultBufferSize = 4.KiB)
        val buffer = pool.allocate(4.KiB)
        buffer.writeText("hello")
        buffer.resetForRead()
        val data = buffer.toNSData()
        assertEquals(5, data.length.toInt())
        buffer.freeNativeMemory()
        val stats = pool.stats()
        assertEquals(stats.poolMisses, stats.currentPoolSize.toLong(), "the buffer is out of the pool: $stats")
    }
}
