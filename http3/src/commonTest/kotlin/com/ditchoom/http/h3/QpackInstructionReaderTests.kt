@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.h3.OwnedStream
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** [QpackInstructionReader] reassembles instructions across arbitrary read boundaries (1 byte at a time). */
class QpackInstructionReaderTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    /** A OwnedStream that replays [bytes] one byte per read() — the worst case for instruction splitting. */
    private class DripStream(
        private val bytes: List<Int>,
    ) : OwnedStream {
        private var i = 0
        override val isOpen get() = i < bytes.size
        override val readPolicy: Deadline = Deadline.Within(15.seconds)
        override val writePolicy: Deadline = Deadline.Within(15.seconds)

        override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> {
            if (i >= bytes.size) return Outcome.failed(End.PeerFinished)
            val buf = FixtureBuffers.allocate(1.bytes)
            buf.writeByte(bytes[i++].toByte())
            buf.resetForRead()
            return Outcome.ok(buf)
        }

        override suspend fun writeAvailable(
            buffer: ReadBuffer,
            deadline: Duration,
        ): WriteResult = WriteResult.Wrote.of(0, 0)

        override suspend fun close() {}
    }

    private fun encodedBytes(instructions: List<QpackEncoderInstruction>): List<Int> {
        val buf = FixtureBuffers.allocate(512.bytes)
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
            val pool = BufferPool(threadingMode = ThreadingMode.SingleThreaded, factory = FixtureBuffers)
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
            val pool = BufferPool(threadingMode = ThreadingMode.SingleThreaded, factory = FixtureBuffers)
            val reader = decoderInstructionsOver(DripStream(emptyList()))
            assertEquals(null, reader.next())
        }

    /** What [next] threw for [wire] dripped a byte at a time, or a failure when it threw nothing. */
    private suspend fun violationOf(wire: List<Int>): Http3Violation =
        try {
            val reader = encoderInstructionsOver(DripStream(wire), BufferPool(factory = FixtureBuffers))
            while (reader.next() != null) Unit
            fail("no violation for ${wire.size} bytes")
        } catch (e: Http3StreamException) {
            e.violation
        }

    /** The head of an instruction: [flags] and [declared] in a [prefixBits]-bit prefix, after [lead]. */
    private fun head(
        lead: List<Int>,
        declared: Long,
        prefixBits: Int,
        flags: Int = 0,
    ): List<Int> {
        val buf = FixtureBuffers.allocate(16.bytes)
        HandwrittenQpack.integer(buf, declared, prefixBits, flags)
        buf.resetForRead()
        return lead + (0 until buf.remaining()).map { buf.readByte().toInt() and 0xFF }
    }

    // The http3-codec fuzzer's crash input: Insert with Name Reference whose value literal declares 3 GiB, a size an Int
    // wrapped to -1073741689.
    @Test
    fun aValueLiteralDeclaredPastTheIntRangeIsOverTheReadBoundAtItsHead() =
        recordedTest {
            val crash = listOf(0xff, 0xff, 0x6d, 0xff, 0xff, 0xff, 0xff, 0xff, 0x0b, 0x01)
            assertEquals(
                Http3Violation.Qpack.QpackInstructionOverReadBound(
                    QpackStream.ENCODER,
                    3_221_225_607L.bytes,
                    MAX_RECEIVED_FRAME_BYTES.bytes,
                ),
                violationOf(crash),
            )
        }

    @Test
    fun aValueLiteralDeclaredNearTwoToTheThirtyOrTheLargestIntegerIsOverTheReadBound() =
        recordedTest {
            for (declared in listOf((1L shl 30) + 135, Int.MAX_VALUE.toLong(), (1L shl 62) - 1)) {
                val wire = head(listOf(STATIC_NAME_REF), declared, prefixBits = 7)
                val total = wire.size + declared
                assertEquals(
                    Http3Violation.Qpack.QpackInstructionOverReadBound(QpackStream.ENCODER, total.bytes, MAX_RECEIVED_FRAME_BYTES.bytes),
                    violationOf(wire),
                )
            }
        }

    @Test
    fun aLiteralNameDeclaredPastTheIntRangeIsOverTheReadBoundBeforeItsValue() =
        recordedTest {
            val declared = (1L shl 31) + 7
            val wire = head(emptyList(), declared, prefixBits = 5, flags = LITERAL_NAME)
            // The value literal takes a byte at least: the instruction is over the bound from the name's head alone.
            val atLeast = wire.size + declared + 1
            assertEquals(
                Http3Violation.Qpack.QpackInstructionOverReadBound(QpackStream.ENCODER, atLeast.bytes, MAX_RECEIVED_FRAME_BYTES.bytes),
                violationOf(wire),
            )
        }

    @Test
    fun aLengthPastTheLargestIntegerIsAMalformedInstruction() =
        recordedTest {
            val wire = listOf(STATIC_NAME_REF, 0x7f) + List(8) { 0xff } + 0x7f
            assertIs<Http3Violation.Qpack.MalformedQpackInstruction>(violationOf(wire))
        }

    private companion object {
        const val STATIC_NAME_REF = 0xc0
        const val LITERAL_NAME = 0x40
    }
}
