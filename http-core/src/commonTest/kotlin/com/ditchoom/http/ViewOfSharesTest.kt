package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.sansio.FieldName
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The views the HTTP codecs take of a field's bytes (a decoded head's values, a request target) are never freed by the code that
 * takes them, so a view must not hold a share of a pooled run: one that did kept the run out of its pool for good (on wasm, linear
 * memory that never returns).
 */
class ViewOfSharesTest {
    private fun pool() =
        BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 8, defaultBufferSize = 64.bytes, factory = BufferFactory.Default)

    @Test
    fun aViewOfAPooledBufferDoesNotPinItsRun() {
        val pool = pool()
        val buffer = pool.allocate(64.bytes)
        buffer.writeText("value")
        buffer.resetForRead()
        val view = viewOf(buffer, 0, 5)
        assertEquals("value", view.readText(5))
        buffer.freeNativeMemory()
        val stats = pool.stats()
        assertEquals(0L, stats.poolMisses - stats.currentPoolSize, "a view left the run out of the pool")
    }

    @Test
    fun aFieldValueReadFromAListOverPooledMemoryDoesNotPinItsRun() {
        val pool = pool()
        val list = FieldList(pool)
        list.addBinary(
            FieldName("x-field"),
            BufferFactory.Default.allocate(5.bytes).also {
                it.writeText("value")
                it.resetForRead()
            },
        )
        assertEquals("value", list.value(0).readText(5))
        list.release()
        val stats = pool.stats()
        assertEquals(0L, stats.poolMisses - stats.currentPoolSize, "a field value's view left the list's arena out of the pool")
    }
}
