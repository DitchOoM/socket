package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class JdkViewsTests {
    @Test
    fun aBlockLentAgainHasTheSameView() {
        val views = JdkViews()
        val blocks = List(3) { BufferFactory.Default.allocate(8.bytes) }
        val first = blocks.map { views.of(it) }
        blocks.forEachIndexed { i, block -> assertSame(first[i], views.of(block)) }
        assertEquals(3, views.held)
    }

    @Test
    fun aNewBlockEachTimeIsNotKeptForEver() {
        val views = JdkViews(atMost = 4)
        var most = 0
        repeat(100) {
            views.of(BufferFactory.Default.allocate(8.bytes))
            most = maxOf(most, views.held)
        }
        assertEquals(4, most)
    }
}
