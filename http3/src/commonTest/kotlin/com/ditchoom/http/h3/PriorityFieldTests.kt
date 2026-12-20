package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferUnderflowException
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.writeText
import com.ditchoom.quic.Interleaving
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.Urgency
import com.ditchoom.testshared.FixtureBuffers
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** The Priority header field (RFC 9218 section 5) and the PRIORITY_UPDATE frame (section 7.1), parsed and written. */
class PriorityFieldTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private fun priority(
        urgency: Int,
        interleaving: Interleaving,
    ): StreamPriority = StreamPriority.Default.withUrgency(urgency(urgency)).withInterleaving(interleaving)

    private fun urgency(level: Int): Urgency = (Urgency.of(level) as Urgency.Made.Ok).urgency

    private fun parsed(value: String): StreamPriority = (PriorityField.parse(value) as PriorityField.Parsed.Priority).priority

    // --- the header field ----------------------------------------------------

    @Test
    fun anEmptyFieldIsTheDefault() = assertEquals(StreamPriority.Default, parsed(""))

    @Test
    fun urgencyAndIncrementalAreRead() {
        assertEquals(priority(0, Interleaving.WholeFirst), parsed("u=0"))
        assertEquals(priority(7, Interleaving.WholeFirst), parsed("u=7"))
        assertEquals(priority(3, Interleaving.Incremental), parsed("i"))
        assertEquals(priority(1, Interleaving.Incremental), parsed("u=1, i"))
        assertEquals(priority(1, Interleaving.Incremental), parsed("i, u=1"))
        assertEquals(priority(5, Interleaving.Incremental), parsed("u=5,i=?1"))
        assertEquals(priority(3, Interleaving.WholeFirst), parsed("i=?0"))
    }

    @Test
    fun aMemberThatIsAbsentKeepsItsDefault() {
        assertEquals(priority(3, Interleaving.Incremental), parsed("i"))
        assertEquals(priority(6, Interleaving.WholeFirst), parsed("u=6"))
    }

    @Test
    fun unknownMembersAreIgnored() {
        assertEquals(priority(2, Interleaving.Incremental), parsed("u=2, foo=bar, i, x=(1 2 3);a=b, y=:AAAA:, z=\"s\", w=1.5"))
        assertEquals(StreamPriority.Default, parsed("extension"))
    }

    @Test
    fun aMemberOfTheWrongTypeOrOutOfRangeIsIgnored() {
        assertEquals(StreamPriority.Default, parsed("u=8"))
        assertEquals(StreamPriority.Default, parsed("u=-1"))
        assertEquals(priority(3, Interleaving.Incremental), parsed("u=\"1\", i"))
        assertEquals(StreamPriority.Default, parsed("u=1.5"))
        assertEquals(StreamPriority.Default, parsed("i=1"))
        assertEquals(StreamPriority.Default, parsed("i=token"))
        assertEquals(priority(2, Interleaving.WholeFirst), parsed("u=2, i=5"))
    }

    @Test
    fun theLastOfARepeatedMemberWins() = assertEquals(priority(5, Interleaving.WholeFirst), parsed("u=1, u=5"))

    @Test
    fun parametersOnMembersAreAccepted() = assertEquals(priority(4, Interleaving.Incremental), parsed("u=4;a=1;b, i;c=?0"))

    @Test
    fun whitespaceAroundMembersIsAccepted() = assertEquals(priority(4, Interleaving.Incremental), parsed("  u=4 ,\ti  "))

    @Test
    fun aFieldThatIsNotADictionaryIsMalformed() {
        for (bad in listOf(
            "U=1",
            "u=",
            "u=1,",
            ",u=1",
            "u=1 i",
            "u=1;",
            "1=u",
            "u=(1",
            "u=\"x",
            "u=:a",
            "u=?2",
            "u=1,,i",
            "=1",
            "u=1;A=1",
        )) {
            assertIs<PriorityField.Parsed.Malformed>(PriorityField.parse(bad), "\"$bad\" is not a Dictionary")
        }
    }

    @Test
    fun aMalformedFieldAmongTheFieldsOfARequestIsTheDefault() {
        assertEquals(StreamPriority.Default, PriorityField.of(listOf(QpackHeaderField("priority", "u=1,"))))
    }

    @Test
    fun repeatedPriorityFieldsAreOneDictionary() {
        val fields = listOf(QpackHeaderField("priority", "u=1"), QpackHeaderField("accept", "*/*"), QpackHeaderField("priority", "i"))
        assertEquals(priority(1, Interleaving.Incremental), PriorityField.of(fields))
        assertEquals(StreamPriority.Default, PriorityField.of(listOf(QpackHeaderField("accept", "*/*"))))
    }

    @Test
    fun theFieldIsWrittenWithOnlyWhatDiffersFromTheDefault() {
        assertEquals("", PriorityField.serialize(StreamPriority.Default))
        assertEquals("u=0", PriorityField.serialize(priority(0, Interleaving.WholeFirst)))
        assertEquals("i", PriorityField.serialize(priority(3, Interleaving.Incremental)))
        assertEquals("u=7, i", PriorityField.serialize(priority(7, Interleaving.Incremental)))
    }

    @Test
    fun everyPriorityRoundTripsThroughItsText() {
        for (level in 0..7) {
            for (interleaving in listOf(Interleaving.Incremental, Interleaving.WholeFirst)) {
                val original = priority(level, interleaving)
                assertEquals(original, parsed(PriorityField.serialize(original)), "u=$level $interleaving")
                assertEquals(original, PriorityField.unpack(PriorityField.pack(original)))
            }
        }
    }

    @Test
    fun urgencyRefusesWhatTheRfcDoesNotDefine() {
        assertIs<Urgency.Made.OutOfRange>(Urgency.of(-1))
        assertIs<Urgency.Made.OutOfRange>(Urgency.of(8))
        assertEquals(0, urgency(0).level)
        assertEquals(7, urgency(7).level)
        assertEquals(3, StreamPriority.Default.urgency.level)
        assertEquals(Interleaving.WholeFirst, StreamPriority.Default.interleaving)
    }

    @Test
    fun aFrameValueThatIsNotAsciiIsMalformedNotAnError() {
        val bytes = FixtureBuffers.allocate(4.bytes)
        bytes.writeByte(0xFF.toByte())
        bytes.writeByte(0xFE.toByte())
        bytes.resetForRead()
        assertIs<PriorityField.Parsed.Malformed>(PriorityField.parse(bytes))
    }

    // --- the PRIORITY_UPDATE frame ---------------------------------------------

    private fun text(value: String) =
        FixtureBuffers.allocate(value.length.coerceAtLeast(1).bytes).also {
            it.writeText(value)
            it.resetForRead()
        }

    private fun encoded(frame: Http3Frame): ByteArray {
        val out = Http3FrameCodec.encode(frame, EncodeContext.Empty, FixtureBuffers)
        return ByteArray(out.remaining()) { out.readByte() }
    }

    private fun buffer(bytes: ByteArray) =
        FixtureBuffers.allocate(bytes.size.coerceAtLeast(1).bytes).also {
            for (b in bytes) it.writeByte(b)
            it.resetForRead()
        }

    private val requestFrameBytes =
        byteArrayOf(
            0x80.toByte(),
            0x0F,
            0x07,
            0x00,
            0x07,
            0x04,
            'u'.code.toByte(),
            '='.code.toByte(),
            '1'.code.toByte(),
            ','.code.toByte(),
            ' '.code.toByte(),
            'i'.code.toByte(),
        )

    @Test
    fun aRequestUpdateIsWrittenAsTheRfcSays() {
        // RFC 9218 section 7.1: type 0xF0700 (a four-byte varint), length, Prioritized Element ID (4), the field value.
        assertContentEquals(requestFrameBytes, encoded(Http3Frame.PriorityUpdateRequest(4, text("u=1, i"))))
    }

    @Test
    fun aPushUpdateIsWrittenWithType0xF0701() {
        val expected = requestFrameBytes.copyOf().also { it[3] = 0x01 }
        assertContentEquals(expected, encoded(Http3Frame.PriorityUpdatePush(4, text("u=1, i"))))
    }

    @Test
    fun theTwoCodecsAgreeOnTheFrame() {
        for (frame in listOf<Http3Frame>(
            Http3Frame.PriorityUpdateRequest(4, text("u=1, i")),
            Http3Frame.PriorityUpdatePush(64, text("")),
        )) {
            val generated = encoded(frame)
            val hand = FixtureBuffers.allocate(64.bytes)
            HandwrittenHttp3FrameCodec.encode(hand, frame, EncodeContext.Empty)
            hand.resetForRead()
            assertContentEquals(generated, ByteArray(hand.remaining()) { hand.readByte() })
        }
    }

    @Test
    fun aRequestUpdateIsReadBack() {
        for (decode in listOf<(ByteArray) -> Http3Frame>(
            { Http3FrameCodec.decode(buffer(it), DecodeContext.Empty) },
            { HandwrittenHttp3FrameCodec.decode(buffer(it), DecodeContext.Empty) },
        )) {
            val frame = decode(requestFrameBytes)
            assertIs<Http3Frame.PriorityUpdateRequest>(frame)
            assertEquals(4, frame.prioritizedElementId)
            assertEquals(priority(1, Interleaving.Incremental), parsed(frame.priorityFieldValue))
        }
    }

    @Test
    fun aPushUpdateIsReadBack() {
        val bytes = requestFrameBytes.copyOf().also { it[3] = 0x01 }
        val frame = Http3FrameCodec.decode(buffer(bytes), DecodeContext.Empty)
        assertIs<Http3Frame.PriorityUpdatePush>(frame)
        assertEquals(4, frame.prioritizedElementId)
    }

    @Test
    fun anUpdateWithAnEmptyFieldValueIsTheDefault() {
        val frame = Http3FrameCodec.decode(buffer(byteArrayOf(0x80.toByte(), 0x0F, 0x07, 0x00, 0x01, 0x08)), DecodeContext.Empty)
        assertIs<Http3Frame.PriorityUpdateRequest>(frame)
        assertEquals(8, frame.prioritizedElementId)
        assertEquals(StreamPriority.Default, parsed(frame.priorityFieldValue))
    }

    @Test
    fun anUpdateThatEndsInsideItsElementIdIsAnError() {
        // Length 1, but the element id is a two-byte varint (0x40 0x04).
        assertFailsWith<BufferUnderflowException> {
            Http3FrameCodec.decode(buffer(byteArrayOf(0x80.toByte(), 0x0F, 0x07, 0x00, 0x01, 0x40)), DecodeContext.Empty)
        }
    }

    private fun parsed(value: com.ditchoom.buffer.ReadBuffer): StreamPriority =
        (PriorityField.parse(value) as PriorityField.Parsed.Priority).priority
}
