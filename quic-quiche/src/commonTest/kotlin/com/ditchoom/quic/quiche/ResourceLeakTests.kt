package com.ditchoom.quic.quiche

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.use
import com.ditchoom.quic.forEach
import kotlin.test.Test

/**
 * Tests that verify deterministic buffers are properly cleaned up.
 * Uses [TrackingBufferFactory] to detect leaks — any buffer allocated
 * but not freed by the end of a test is a failure.
 *
 * Demonstrates correct cleanup patterns: [use] for scoped ownership,
 * [freeIfNeeded] for buffers received from reads.
 */
class ResourceLeakTests {
    // --- TrackingBufferFactory self-tests ---

    @Test
    fun trackingFactory_detectsLeak() {
        val factory = TrackingBufferFactory()
        val buf = factory.allocate(10.bytes)
        factory.assertLiveCount(1)

        buf.freeNativeMemory()
        factory.assertLiveCount(0)
        factory.assertNoLeaks()
    }

    @Test
    fun trackingFactory_usePattern_freesAutomatically() {
        val factory = TrackingBufferFactory()
        factory.allocate(10.bytes).use { buf ->
            buf.writeByte(42)
        }
        factory.assertNoLeaks()
    }

    @Test
    fun trackingFactory_doubleFree_isIdempotent() {
        val factory = TrackingBufferFactory()
        val buf = factory.allocate(10.bytes)
        buf.freeNativeMemory()
        buf.freeNativeMemory() // should not throw or double-count
        factory.assertLiveCount(0)
        factory.assertNoLeaks()
    }

    @Test
    fun trackingFactory_multipleAllocations() {
        val factory = TrackingBufferFactory()
        val bufs = (0 until 10).map { factory.allocate(8.bytes) }
        factory.assertLiveCount(10)

        bufs.take(5).forEach { it.freeNativeMemory() }
        factory.assertLiveCount(5)

        bufs.drop(5).forEach { it.freeNativeMemory() }
        factory.assertNoLeaks()
    }

    @Test
    fun trackingFactory_wrap_notTracked() {
        val factory = TrackingBufferFactory()
        factory.wrap("hello".encodeToByteArray())
        // wrap() creates heap-backed buffers, not tracked
        factory.assertLiveCount(0)
        factory.assertNoLeaks()
    }
}
