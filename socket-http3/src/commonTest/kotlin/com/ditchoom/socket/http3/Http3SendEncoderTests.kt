package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.socket.http3.codec.Http3FrameCodec
import com.ditchoom.socket.http3.codec.Http3FuzzGenerators
import com.ditchoom.socket.http3.codec.Http3FuzzGenerators.SeededEntropy
import com.ditchoom.socket.http3.codec.Http3StreamId
import com.ditchoom.socket.http3.codec.Http3StreamType
import com.ditchoom.socket.http3.codec.InsertCountDelta
import com.ditchoom.socket.http3.codec.QpackDecoderInstruction
import com.ditchoom.socket.http3.codec.QpackDecoderInstructionCodec
import com.ditchoom.socket.http3.codec.QpackDecoderInstructionEncoder
import com.ditchoom.socket.http3.codec.QpackEncoderInstruction
import com.ditchoom.socket.http3.codec.QpackEncoderInstructionCodec
import com.ditchoom.socket.http3.codec.QpackEncoderInstructionEncoder
import com.ditchoom.socket.http3.codec.VarIntCodec
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The encoders HTTP/3 sends with write exactly the size they state, and the same bytes as the codecs the receive side
 * reads: the generated `Http3FrameCodec` and the QPACK instruction codecs.
 */
class Http3SendEncoderTests {
    @Test
    fun everyFrameIsTheGeneratedCodecsBytesAtItsStatedSize() {
        val e = SeededEntropy(0x0A7_0001)
        val pool = BufferPool(factory = BufferFactory.Default)
        repeat(3000) { i ->
            val frame = Http3FuzzGenerators.frame(e)
            val expected = Http3FrameCodec.encode(frame, EncodeContext.Empty, pool).bytes()
            assertEquals(expected, encoded(frame, Http3FrameEncoder), "frame#$i $frame")
        }
    }

    @Test
    fun aDataPieceIsADataFrameOfItsRangeAndLeavesTheBodyUnmoved() {
        for (factory in listOf(BufferFactory.Default, BufferFactory.managed())) {
            val body = factory.allocate(100)
            repeat(100) { body.writeByte(it.toByte()) }
            body.resetForRead()
            body.position(10)
            val piece = Http3DataPiece(offset = 20, length = 70)
            val wire = encoded(body, piece)
            assertEquals(listOf<Byte>(0x00, 0x40, 70) + List(70) { (30 + it).toByte() }, wire, "from $factory")
            assertEquals(10, body.position(), "the body's position")
            assertEquals(100, body.limit(), "the body's limit")
        }
    }

    @Test
    fun aPushStreamHeaderIsItsTypeThenThePushId() {
        for (pushId in listOf(0L, 63L, 64L, 16_383L, 16_384L, 1L shl 30, VarIntCodec.MAX_VALUE)) {
            val expected = BufferFactory.Default.allocate(16)
            VarIntCodec.encode(expected, Http3StreamType.PUSH, EncodeContext.Empty)
            VarIntCodec.encode(expected, pushId, EncodeContext.Empty)
            expected.resetForRead()
            assertEquals(expected.bytes(), encoded(pushId, PushStreamHeader), "push id $pushId")
        }
    }

    @Test
    fun everyEncoderInstructionIsTheCodecsBytesAtItsStatedSize() {
        val strings = listOf("", "a", "www.example.com", "x".repeat(200), "ünïcödé", "custom-value-" + "z".repeat(40))
        val instructions =
            buildList {
                for (n in listOf(0L, 30L, 31L, 62L, 63L, 64L, 4096L, 1L shl 40)) {
                    add(QpackEncoderInstruction.SetCapacity(n))
                    add(QpackEncoderInstruction.Duplicate(n))
                    for (s in strings) add(QpackEncoderInstruction.InsertWithNameRef(n, n % 2 == 0L, s))
                }
                for (name in strings) for (value in strings) add(QpackEncoderInstruction.InsertWithLiteralName(name, value))
            }
        for (instruction in instructions) {
            val expected = BufferFactory.Default.allocate(1024)
            QpackEncoderInstructionCodec.encode(expected, instruction)
            expected.resetForRead()
            assertEquals(expected.bytes(), encoded(instruction, QpackEncoderInstructionEncoder), "$instruction")
        }
    }

    @Test
    fun everyDecoderInstructionIsTheCodecsBytesAtItsStatedSize() {
        val instructions =
            buildList {
                for (n in listOf(0L, 62L, 63L, 126L, 127L, 128L, 1L shl 20, 1L shl 50)) {
                    add(QpackDecoderInstruction.SectionAck(Http3StreamId(n)))
                    add(QpackDecoderInstruction.StreamCancellation(Http3StreamId(n)))
                    add(QpackDecoderInstruction.InsertCountIncrement(InsertCountDelta(n)))
                }
            }
        for (instruction in instructions) {
            val expected = BufferFactory.Default.allocate(32)
            QpackDecoderInstructionCodec.encode(expected, instruction)
            expected.resetForRead()
            assertEquals(expected.bytes(), encoded(instruction, QpackDecoderInstructionEncoder), "$instruction")
        }
    }

    /** What [encoder] writes for [value], checked against the exact size it states. */
    private fun <T> encoded(
        value: T,
        encoder: Encoder<T>,
    ): List<Byte> {
        val stated = (encoder.wireSize(value, EncodeContext.Empty) as WireSize.Exact).bytes
        val buffer = BufferFactory.Default.allocate(stated + 64)
        encoder.encode(buffer, value, EncodeContext.Empty)
        assertEquals(stated, buffer.position(), "the size $encoder states for $value")
        buffer.resetForRead()
        return buffer.bytes()
    }

    private fun ReadBuffer.bytes(): List<Byte> = List(remaining()) { get(position() + it) }
}
