package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.quic.QuicNativeMemoryRequiredException
import com.ditchoom.quic.QuicWriteTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The typed rejection a write produces for a buffer without native memory (#502) must say, in its
 * message, everything a caller needs to fix the call site: which write and where to allocate from. This
 * pins the message composition on every target this module builds, browsers included.
 */
class QuicNativeMemoryRequiredExceptionTests {
    @Test
    fun streamRejectionNamesTheStreamAndTheFix() {
        val buffer = BufferFactory.managed().allocate(3.bytes)
        val e = QuicNativeMemoryRequiredException.forBuffer(QuicWriteTarget.Stream(4), buffer)
        assertIs<IllegalArgumentException>(e, "a caller-contract violation, not a peer event")
        assertEquals(QuicWriteTarget.Stream(4), e.target)
        val message = e.message ?: ""
        assertTrue(message.contains("a write on stream 4"), message)
        assertTrue(message.contains("QuicConnection.bufferFactory"), message)
        assertTrue(message.contains("BufferFactory.deterministic()"), message)
        assertTrue(message.contains("Nothing was sent"), message)
        val bufferType = buffer::class.simpleName ?: "ReadBuffer"
        assertTrue(message.contains(bufferType), "the message must name the buffer's type: $message")
    }

    @Test
    fun datagramRejectionNamesTheDatagramSend() {
        val buffer = BufferFactory.managed().allocate(3.bytes)
        val e = QuicNativeMemoryRequiredException.forBuffer(QuicWriteTarget.Datagram, buffer)
        assertEquals(QuicWriteTarget.Datagram, e.target)
        assertTrue((e.message ?: "").contains("datagramChannel().send"), e.message)
    }
}
