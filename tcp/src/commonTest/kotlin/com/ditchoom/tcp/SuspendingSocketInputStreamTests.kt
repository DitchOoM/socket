package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer.Companion.EMPTY_BUFFER
import com.ditchoom.transport.ByteIn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ScriptedChunks
import com.ditchoom.transport.ScriptedIn
import com.ditchoom.transport.send
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * A [ByteIn] that has one byte per read, starting from [start] and incrementing, as a scripted link whose chunks are single bytes.
 */
@OptIn(InternalSocketApi::class)
private fun incrementingByteSource(start: Byte = 0): ByteIn =
    ScriptedIn(ScriptedChunks().also { chunks -> repeat(16) { chunks.send(((start + it).toChar()).toString()) } })

class SuspendingSocketInputStreamTests {
    @Test
    fun ensureBufferSize_doNotReadAhead_NoCurrentBuffer_NotFragmented() =
        runTest {
            // Single byte 0 per read.
            val source = incrementingByteSource(start = 0)
            val inputStream = SuspendingSocketInputStream(100.seconds, source)
            assertEquals(EMPTY_BUFFER, inputStream.ensureBufferSize(0))
            assertNull(inputStream.currentBuffer)
            val oneByteBuffer = inputStream.ensureBufferSize(1)
            assertEquals(0, oneByteBuffer.position())
            assertEquals(1, oneByteBuffer.limit())
            assertEquals(0, oneByteBuffer.readByte())
        }

    @Test
    fun ensureBufferSize_doNotReadAhead_NoCurrentBuffer_Fragmented() =
        runTest {
            val source = incrementingByteSource(start = 0)
            val inputStream = SuspendingSocketInputStream(100.seconds, source)
            assertEquals(EMPTY_BUFFER, inputStream.ensureBufferSize(0))
            assertNull(inputStream.currentBuffer)
            val twoByteBuffer = inputStream.ensureBufferSize(2)
            assertEquals(0, twoByteBuffer.position())
            assertEquals(2, twoByteBuffer.limit())
            assertEquals(0, twoByteBuffer.readByte())
            assertEquals(1, twoByteBuffer.readByte())
        }

    @Test
    fun ensureBufferSize_doNotReadAhead_HasCurrentBuffer_Fragmented() =
        runTest {
            val source = incrementingByteSource(start = 1)
            val inputStream = SuspendingSocketInputStream(100.seconds, source)
            inputStream.currentBuffer = BufferFactory.Default.wrap(byteArrayOf(0))
            assertEquals(EMPTY_BUFFER, inputStream.ensureBufferSize(0))
            val twoByteBuffer = inputStream.ensureBufferSize(2)
            assertEquals(0, twoByteBuffer.position())
            assertEquals(2, twoByteBuffer.limit())
            assertEquals(0, twoByteBuffer.readByte())
            assertEquals(1, twoByteBuffer.readByte())
        }

    @Test
    fun ensureBufferSize_shouldReadAhead_HasDeferredBuffer_HasCurrentBuffer_Fragmented() =
        runTest {
            val source = incrementingByteSource(start = 1)
            val inputStream = SuspendingSocketInputStream(100.seconds, source)
            inputStream.currentBuffer = BufferFactory.Default.wrap(byteArrayOf(0))
            assertEquals(EMPTY_BUFFER, inputStream.ensureBufferSize(0))
            assertEquals(0, inputStream.readByte())
            assertEquals(1, inputStream.readByte())
            assertEquals(2, inputStream.readByte())
            assertEquals(3, inputStream.readByte())
        }

    @Test
    fun ensureBufferSize_nullSize_NoCurrentBuffer() =
        runTest {
            val source = incrementingByteSource(start = 1)
            val inputStream = SuspendingSocketInputStream(100.seconds, source)
            inputStream.currentBuffer = BufferFactory.Default.wrap(byteArrayOf(0))
            assertEquals(EMPTY_BUFFER, inputStream.ensureBufferSize(0))
            assertEquals(0, inputStream.readByte())
            assertEquals(1, inputStream.readByte())
            assertEquals(2, inputStream.readByte())
            assertEquals(3, inputStream.readByte())
        }
}
