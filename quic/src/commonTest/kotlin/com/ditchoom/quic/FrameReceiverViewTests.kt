package com.ditchoom.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ViewGone
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.ViewCodec
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.readBytes
import com.ditchoom.buffer.stream.StreamProcessor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A one-byte length, then that many bytes of body, decoded to a view of the body: what a codec of raw payloads does. */
private object BodyViewCodec : ViewCodec<ReadBuffer>, FrameDetector {
    override val wireSize: WireSize = WireSize.atLeast(1.bytes)

    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) {
        buffer.writeByte(value.remaining().toByte())
        buffer.write(value)
    }

    override fun wireSize(
        value: ReadBuffer,
        context: EncodeContext,
    ): WireSize = WireSize.exact((1 + value.remaining()).bytes)

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): ReadBuffer {
        buffer.readByte()
        return buffer.readBytes(buffer.remaining())
    }

    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize =
        if (stream.available() < baseOffset + 1) {
            FrameSize.NeedsMoreData
        } else {
            FrameSize.declared(0, 1L + stream.peekByte(baseOffset))
        }
}

/**
 * A loop callback's value is borrowed: its views read the frame inside the callback, and any use of them after it returned
 * throws [ViewGone], however long after and whichever frame the stream's buffer holds by then. Before the views were
 * checked, a kept body read the next frame's bytes (or recycled memory) and nothing said so.
 */
class FrameReceiverViewTests {
    private fun frames(vararg bodies: String): ReadBuffer {
        val buffer = BufferFactory.Default.allocate(bodies.sumOf { it.length + 1 }.bytes)
        for (body in bodies) {
            buffer.writeByte(body.length.toByte())
            for (c in body) buffer.writeByte(c.code.toByte())
        }
        buffer.resetForRead()
        return buffer
    }

    private fun ReadBuffer.text(): String = buildString { while (hasRemaining()) append(readByte().toInt().toChar()) }

    @Test
    fun aValueKeptPastItsCallbackThrowsViewGone() {
        val seen = ArrayList<String>()
        val kept = ArrayList<ReadBuffer>()
        val receiver =
            FrameReceiver(BodyViewCodec, BodyViewCodec, 64.bytes, ScriptedStream().send, { body: ReadBuffer, _ ->
                kept += body
                seen += body.slice().text() // read inside the callback: the frame's own bytes
            })
        val received = frames("ab", "cd")
        receiver.onBytes(received)
        assertEquals(listOf("ab", "cd"), seen)
        // The stream's buffer is the stream's again; a kept body is refused, not read.
        assertFailsWith<ViewGone> { kept[0].readByte() }
        assertFailsWith<ViewGone> { kept[1].remaining() }
        // Even after the stream lends the next bytes to the next callback.
        receiver.onBytes(frames("ef"))
        assertFailsWith<ViewGone> { kept[0].readByte() }
        assertEquals("ef", seen.last())
    }

    @Test
    fun aValueUsedInsideItsCallbackReadsItsOwnFrame() {
        val bodies = ArrayList<String>()
        val receiver =
            FrameReceiver(BodyViewCodec, BodyViewCodec, 64.bytes, ScriptedStream().send, { body: ReadBuffer, _ ->
                bodies += body.text()
            })
        receiver.onBytes(frames("one", "two", "three"))
        assertEquals(listOf("one", "two", "three"), bodies)
    }
}
