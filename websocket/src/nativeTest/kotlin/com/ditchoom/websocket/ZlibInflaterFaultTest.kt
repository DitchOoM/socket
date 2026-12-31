package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Only bad input becomes CORRUPT (and so 1007): a buffer the library cannot read is our own failure, which the link ends with. */
class ZlibInflaterFaultTest {
    private fun inflater(): WsInflater = context(BufferFactory.managed()) { newInflater() }

    private fun out() = Growable(BufferFactory.managed(), 1024, Long.MAX_VALUE)

    @Test
    fun aBufferThatHidesItsMemoryIsOurFailureNotCorruptData() {
        val real = byteArrayOf(1, 2, 3, 4).buffer()
        val opaque = object : ReadBuffer by real {}
        assertFailsWith<IllegalStateException> { inflater().inflate(opaque, out()) }
    }

    @Test
    fun badBytesAreCorrupt() {
        val bad = byteArrayOf(-1, -1, -1, -1, -1, -1, -1, -1).buffer()
        assertEquals(WsInflater.CORRUPT, inflater().inflate(bad, out()))
    }
}
