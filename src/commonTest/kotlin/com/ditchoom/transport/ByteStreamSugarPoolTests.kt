package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.flow.ByteSource
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.pool.BufferPool
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The sugar that consumes a read in place (readString, readInto, readFlowString) gives the read's buffer back: a socket's
 * read buffers are pooled and return to the pool when freed, so a buffer the sugar drops is one the pool must allocate
 * again. Over a pooled source, every call after the first reuses the same buffer.
 */
class ByteStreamSugarPoolTests {
    /** Each read takes "hi" in a buffer from [pool], as a socket's read takes one from its read pool. */
    private class PooledSource(
        val pool: BufferPool,
    ) : ByteSource {
        override val isOpen: Boolean = true
        override val readPolicy: ReadPolicy = ReadPolicy.Bounded(10.seconds)

        override suspend fun read(deadline: Duration): ReadResult {
            val buffer = pool.acquire(16) as PlatformBuffer
            buffer.writeByte('h'.code.toByte())
            buffer.writeByte('i'.code.toByte())
            buffer.resetForRead()
            return ReadResult.Data(buffer)
        }
    }

    private fun pooledSource() = PooledSource(BufferPool(defaultBufferSize = 16))

    @Test
    fun readStringGivesTheReadBufferBack() =
        runTest {
            val source = pooledSource()
            repeat(CALLS) { assertEquals("hi", source.readString()) }
            assertEquals(1L, source.pool.stats().poolMisses, "buffers the pool allocated over $CALLS readString calls")
        }

    @Test
    fun readIntoGivesTheReadBufferBack() =
        runTest {
            val source = pooledSource()
            val into = BufferFactory.Default.allocate(2 * CALLS)
            repeat(CALLS) { assertEquals(2, source.readInto(into)) }
            assertEquals(1L, source.pool.stats().poolMisses, "buffers the pool allocated over $CALLS readInto calls")
        }

    @Test
    fun readFlowStringGivesEachReadBufferBack() =
        runTest {
            val source = pooledSource()
            assertEquals(List(CALLS) { "hi" }, source.readFlowString(Charset.UTF8).take(CALLS).toList())
            assertEquals(1L, source.pool.stats().poolMisses, "buffers the pool allocated over $CALLS flowed strings")
        }

    private companion object {
        const val CALLS = 10
    }
}
