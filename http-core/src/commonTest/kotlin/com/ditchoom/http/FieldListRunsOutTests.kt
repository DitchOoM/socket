@file:OptIn(ExperimentalHttpApi::class)

package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.writeText
import com.ditchoom.sansio.FieldName
import kotlin.test.Test
import kotlin.test.assertEquals

class FieldListRunsOutTests {
    /** A field value is copied into the list's arena: the view taken of it goes back, so a caller's pooled value is not pinned. */
    @Test
    fun aPooledValueIsNotPinnedByTheListItWasCopiedInto() {
        val pool = BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 8, defaultBufferSize = 64.bytes, factory = BufferFactory.Default)
        val value = pool.allocate(64.bytes)
        value.writeText("value")
        value.resetForRead()
        FieldList(BufferFactory.Default).addBinary(FieldName("x-field"), value)
        value.freeNativeMemory()
        val stats = pool.stats()
        assertEquals(0L, stats.poolMisses - stats.currentPoolSize, "the list left the caller's run out of the pool")
    }
}
