package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.http.h3.DEFAULT_MAX_BLOCKED_STREAMS
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Fault
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamId
import com.ditchoom.http.h3.InsertCount
import com.ditchoom.http.h3.InsertCountDelta
import com.ditchoom.http.h3.QpackDecoderInstruction
import com.ditchoom.http.h3.QpackEncoderInstruction
import com.ditchoom.http.h3.QpackFieldSectionPrefix
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.QpackPrefixedInteger
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlinx.coroutines.awaitCancellation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * RFC 9114 §4.2.2: a field section is held to a decoded size (names + values + 32 per field) *while it decodes*, so a
 * few encoded bytes cannot be made to expand far past it; and the refusal leaves QPACK consistent (RFC 9204 §4.4.2).
 */
class QpackFieldSectionLimitTests {
    private val emitted = mutableListOf<QpackDecoderInstruction>()

    private fun decoder(limit: Long) =
        QpackDecoder(4096, RecordingQpackDecoderStream { emitted += it }, limit, DEFAULT_MAX_BLOCKED_STREAMS) { awaitCancellation() }

    private val big = QpackEncoderInstruction.InsertWithLiteralName("x-big", "v".repeat(100)) // 5 + 100 + 32 = 137

    private fun section(
        requiredInsertCount: Long,
        base: Long,
        writeLines: PlatformBuffer.() -> Unit,
    ): PlatformBuffer {
        val buf = BufferFactory.Default.allocate(4096)
        QpackFieldSectionPrefix.encode(buf, InsertCount(requiredInsertCount), base, 4096 / 32)
        buf.writeLines()
        buf.resetForRead()
        return buf
    }

    private fun PlatformBuffer.dynamicIndexed(relativeIndex: Long) =
        QpackPrefixedInteger.encode(this, relativeIndex, prefixBits = 6, firstByteFlags = 0x80)

    private val stream = Http3StreamId(4L)

    @Test
    fun aSectionAtTheLimitDecodes_andOneByteOverIsRefused() =
        recordedTest {
            val atLimit = decoder(limit = 2 * 137)
            atLimit.applyEncoderInstruction(QpackEncoderInstruction.SetCapacity(4096))
            atLimit.applyEncoderInstruction(big)
            val two = section(1, 1) { repeat(2) { dynamicIndexed(0) } }
            assertEquals(2, atLimit.decodeSection(two, stream, null).size)

            val over = decoder(limit = 2 * 137 - 1)
            over.applyEncoderInstruction(QpackEncoderInstruction.SetCapacity(4096))
            over.applyEncoderInstruction(big)
            val refused =
                assertFailsWith<Http3StreamException> {
                    over.decodeSection(
                        section(1, 1) { repeat(2) { dynamicIndexed(0) } },
                        stream,
                        null,
                    )
                }
            assertEquals(Http3Fault.FieldSectionTooLarge(2 * 137 - 1), refused.violation)
            assertEquals(
                Http3ErrorCode.MESSAGE_ERROR,
                refused.errorCode,
                "a stream error, not QPACK_DECOMPRESSION_FAILED: the connection's table is intact",
            )
        }

    @Test
    fun aFewEncodedBytesCannotExpandPastTheLimit() =
        recordedTest {
            val d = decoder(limit = 1000)
            d.applyEncoderInstruction(QpackEncoderInstruction.SetCapacity(4096))
            d.applyEncoderInstruction(big)
            // 60 one-byte references: 60 encoded bytes that would decode to 8220.
            val bomb = section(1, 1) { repeat(60) { dynamicIndexed(0) } }
            assertTrue(bomb.remaining() < 70)
            val refused = assertFailsWith<Http3StreamException> { d.decodeSection(bomb, stream, null) }
            assertIs<Http3Fault.FieldSectionTooLarge>(refused.violation)
        }

    @Test
    fun aLiteralLongerThanTheLimitIsRefusedBeforeAStringIsMadeOfIt() =
        recordedTest {
            val d = decoder(limit = 100)
            // RIC 0: a literal-name field whose 3-bit length prefix says 7 + continuation = 2000 name bytes, all present.
            val buf = BufferFactory.Default.allocate(4096)
            QpackFieldSectionPrefix.encode(buf, InsertCount(0), 0, 4096 / 32)
            QpackPrefixedInteger.encode(buf, 2000, prefixBits = 3, firstByteFlags = 0x20)
            repeat(2000) { buf.writeByte('n'.code.toByte()) }
            QpackPrefixedInteger.encode(buf, 1, prefixBits = 7)
            buf.writeByte('v'.code.toByte())
            buf.resetForRead()
            val refused = assertFailsWith<Http3StreamException> { d.decodeSection(buf, stream, null) }
            assertEquals(Http3Fault.FieldSectionTooLarge(100), refused.violation)
            assertTrue(
                emitted.none {
                    it is QpackDecoderInstruction.StreamCancellation
                },
                "a static-only section holds no table entry: nothing to cancel",
            )
        }

    @Test
    fun aRefusedSectionIsCancelledNotAcknowledged_andTheNextOneStaysConsistent() =
        recordedTest {
            val d = decoder(limit = 200)
            d.applyEncoderInstruction(QpackEncoderInstruction.SetCapacity(4096))
            d.applyEncoderInstruction(big) // abs 0
            assertFailsWith<Http3StreamException> { d.decodeSection(section(1, 1) { repeat(3) { dynamicIndexed(0) } }, stream, null) }

            // The table is as the encoder stream left it: a later insert and a later section behave as if nothing happened.
            d.applyEncoderInstruction(QpackEncoderInstruction.InsertWithLiteralName("x-c", "1")) // abs 1
            val ok = d.decodeSection(section(2, 2) { dynamicIndexed(0) }, Http3StreamId(8L), null)
            assertEquals(listOf(QpackHeaderField("x-c", "1")), ok)

            assertEquals(
                listOf(
                    QpackDecoderInstruction.InsertCountIncrement(InsertCountDelta(1)),
                    QpackDecoderInstruction.StreamCancellation(stream),
                    QpackDecoderInstruction.InsertCountIncrement(InsertCountDelta(1)),
                    QpackDecoderInstruction.SectionAck(Http3StreamId(8L)),
                ),
                emitted,
                "the refused section is cancelled (§4.4.2), never acknowledged; increments still cover each insert exactly once",
            )
        }
}
