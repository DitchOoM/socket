package com.ditchoom.socket.http3.codec

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ByteStream
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.socket.http3.decoderInstructionsOver
import com.ditchoom.socket.http3.encoderInstructionsOver
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** [QpackInstructionReader] reassembles instructions across arbitrary read boundaries (1 byte at a time). */
class QpackInstructionReaderTests {
    /** A ByteStream that replays [bytes] one byte per read() — the worst case for instruction splitting. */
    private class DripStream(
        private val bytes: List<Int>,
    ) : ByteStream {
        private var i = 0
        override val isOpen get() = i < bytes.size
        override val readPolicy: ReadPolicy = ReadPolicy.Bounded(15.seconds)
        override val writePolicy: WritePolicy = WritePolicy.Bounded(15.seconds)

        override suspend fun read(deadline: Duration): ReadResult {
            if (i >= bytes.size) return ReadResult.End
            val buf = BufferFactory.Default.allocate(1)
            buf.writeByte(bytes[i++].toByte())
            buf.resetForRead()
            return ReadResult.Data(buf)
        }

        override suspend fun write(
            buffer: ReadBuffer,
            deadline: Duration,
        ): BytesWritten = BytesWritten(0)

        override suspend fun close() {}
    }

    private fun encodedBytes(instructions: List<QpackEncoderInstruction>): List<Int> {
        val buf = BufferFactory.Default.allocate(512)
        instructions.forEach { QpackEncoderInstructionCodec.encode(buf, it) }
        buf.resetForRead()
        return (0 until buf.remaining()).map { buf.readByte().toInt() and 0xFF }
    }

    @Test
    fun reassemblesEncoderInstructionsSplitAcrossReads() =
        recordedTest {
            val instructions =
                listOf(
                    QpackEncoderInstruction.SetCapacity(4096),
                    QpackEncoderInstruction.InsertWithLiteralName("x-long-header-name", "a-long-header-value-here"),
                    QpackEncoderInstruction.InsertWithNameRef(0, isStatic = true, value = "example.com"),
                    QpackEncoderInstruction.Duplicate(0),
                )
            val pool = BufferPool(threadingMode = ThreadingMode.SingleThreaded, factory = BufferFactory.Default)
            val reader = encoderInstructionsOver(DripStream(encodedBytes(instructions)), pool)

            val decoded =
                buildList {
                    while (true) {
                        add(reader.next() ?: break)
                    }
                }
            assertEquals(instructions, decoded)
        }

    @Test
    fun cleanEndReturnsNull() =
        recordedTest {
            val pool = BufferPool(threadingMode = ThreadingMode.SingleThreaded, factory = BufferFactory.Default)
            val reader = decoderInstructionsOver(DripStream(emptyList()))
            assertEquals(null, reader.next())
        }
}
