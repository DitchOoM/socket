@file:OptIn(RawPoolApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.RawPoolApi
import com.ditchoom.buffer.pool.ThreadingMode
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The sizes a socket's read buffer is asked for are the pool's to round: a request above 1 MiB that is not a power of two
 * (the 2.5 MiB a Linux `SO_RCVBUF` autotunes to) is taken, given back and taken again from the pool, with no second
 * allocation. This is why no size is rounded up to a power of two before it is asked for.
 */
class PoolHitSizesTests {
    @Test
    fun aRequestThePoolRoundsIsFoundAgainOnTheNextAcquire() {
        val sizes = intArrayOf(3_000, 70_000, 1 shl 20, (1.5 * (1 shl 20)).toInt(), (2.5 * (1 shl 20)).toInt(), 5_000_000, 33_000_001)
        for (size in sizes) {
            val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = BufferFactory.Default)
            val first = pool.acquireRaw(size.bytes)
            pool.releaseRaw(first)
            val second = pool.acquireRaw(size.bytes)
            pool.releaseRaw(second)
            val stats = pool.stats()
            assertEquals(1L, stats.poolMisses, "a request of $size bytes allocated once")
            assertEquals(1L, stats.poolHits, "the second request of $size bytes was found in the pool")
            // wasm's linear memory is not garbage collected: the pool's one buffer goes back before the next size takes its own.
            pool.clear()
        }
    }
}
