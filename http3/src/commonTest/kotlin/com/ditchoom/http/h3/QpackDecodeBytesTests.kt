package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.Huffman
import com.ditchoom.testshared.FixtureBuffers
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * The decoder puts each regular field's value into the section's arena as the octets the wire carried (raw, Huffman-decoded, or a
 * table entry's text), with no String made of it: what the fields hold is read back here as octets, and a value that is not UTF-8,
 * a section past its size, and a pseudo-header after a regular field are refused as they were when each value was a String.
 */
class QpackDecodeBytesTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val memory = BufferFactory.managed()

    private fun read(
        decoder: QpackDecoder,
        section: ReadBuffer,
    ): QpackSectionRead = decoder.read(section, null, memory)

    private fun decode(
        decoder: QpackDecoder,
        section: ReadBuffer,
    ): ReceivedSection = assertIs<QpackSectionRead.Fields>(read(decoder, section)).section

    private fun octetsOf(
        fields: H3Fields,
        index: Int,
    ): List<Int> {
        val view = fields.value(index)
        return List(view.remaining()) { view[view.position() + it].toInt() and 0xFF }
    }

    private fun utf8(text: String): List<Int> = text.encodeToByteArray().map { it.toInt() and 0xFF }

    private fun violationOf(block: () -> Unit): Http3Violation = assertFailsWith<Http3StreamException> { block() }.violation

    @Test
    fun eachValueIsTheOctetsItWasOnTheWire() {
        val wire =
            listOf(
                QpackHeaderField(":status", "200"),
                // A static-table line with a value (index 31).
                QpackHeaderField("accept-encoding", "gzip, deflate"),
                // A static name, a raw value (Huffman would not be shorter) and a Huffman one.
                QpackHeaderField("content-type", "application/json"),
                QpackHeaderField("server", "x"),
                QpackHeaderField("date", "Sun, 20 Dec 2026 10:00:00 GMT"),
                // A literal name, and a value that is not ASCII.
                QpackHeaderField("x-request-id", "0123456789abcdef"),
                QpackHeaderField("x-greeting", "h\u00e9llo w\u00f6rld \u2713 \uD83D\uDE00"),
                QpackHeaderField("x-empty", ""),
            )
        val received = decode(QpackDecoder(0), H3Wire.section(wire))
        assertEquals(listOf(wire[0]), received.pseudo)
        assertEquals(wire.size - 1, received.fields.size)
        for ((i, field) in wire.drop(1).withIndex()) {
            assertEquals(field.name, received.fields.name(i).text)
            assertEquals(utf8(field.value), octetsOf(received.fields, i), field.name)
        }
        assertEquals(wire, received.asList())
        received.release()
    }

    @Test
    fun aHuffmanValueIsDecodedIntoTheArena() {
        // Long enough that Huffman is the shorter form, so the line the codec wrote is H=1.
        val text = "no-store, no-cache, must-revalidate, max-age=0, private"
        val section = H3Wire.section(listOf(QpackHeaderField("x-cache-policy", text)))
        val received = decode(QpackDecoder(0), section)
        assertEquals(utf8(text), octetsOf(received.fields, 0))
        received.release()
    }

    @Test
    fun aDynamicTableValueIsCopiedAndTheArenaGrowsPastItsFirstSize() {
        val decoder = QpackDecoder(4096)
        decoder.receive(QpackEncoderInstruction.SetCapacity(4096))
        decoder.receive(QpackEncoderInstruction.InsertWithLiteralName("x-dyn", "h\u00e9llo"))
        val lines = 300
        val section = FixtureBuffers.allocate(4096.bytes)
        HandwrittenQpack.prefix(section, 1, 1)
        repeat(lines) { HandwrittenQpack.integer(section, 0, prefixBits = 6, flags = 0x80) }
        section.resetForRead()
        // 300 one-byte lines give an arena sized from them (about 500 B); the 300 values are 2.1 KB.
        val received = decode(decoder, section)
        assertEquals(lines, received.fields.size)
        for (i in 0 until lines) {
            assertEquals("x-dyn", received.fields.name(i).text)
            assertEquals(utf8("h\u00e9llo"), octetsOf(received.fields, i))
        }
        received.release()
    }

    private fun literalLine(
        out: ReadBufferBuilder,
        value: List<Int>,
        huffman: Boolean = false,
    ) {
        out.bytes += 0x21 // literal name, 1 byte, no Huffman
        out.bytes += 'x'.code
        if (huffman) {
            val raw = FixtureBuffers.allocate(value.size.bytes)
            for (b in value) raw.writeByte(b.toByte())
            raw.resetForRead()
            val coded = FixtureBuffers.allocate((value.size * 2).bytes)
            Huffman.encode(raw, 0, value.size, coded)
            coded.resetForRead()
            out.bytes += 0x80 or coded.remaining()
            while (coded.hasRemaining()) out.bytes += coded.readByte().toInt() and 0xFF
        } else {
            out.bytes += value.size
            out.bytes += value
        }
    }

    private class ReadBufferBuilder {
        val bytes = mutableListOf(0, 0) // Required Insert Count 0, Delta Base 0

        fun buffer(): ReadBuffer = bufferOf(ByteArray(bytes.size) { bytes[it].toByte() })
    }

    @Test
    fun aRawValueThatIsNotUtf8IsADecompressionFailure() {
        val wire = ReadBufferBuilder().also { literalLine(it, listOf(0xC3, 0x28)) }
        assertIs<Http3Violation.Qpack.QpackDecompressionFailed>(violationOf { read(QpackDecoder(0), wire.buffer()) })
    }

    @Test
    fun aHuffmanValueThatIsNotUtf8IsADecompressionFailure() {
        val wire = ReadBufferBuilder().also { literalLine(it, listOf(0xC3, 0x28), huffman = true) }
        assertIs<Http3Violation.Qpack.QpackDecompressionFailed>(violationOf { read(QpackDecoder(0), wire.buffer()) })
    }

    @Test
    fun aValueOverTheSectionLimitIsRefusedBeforeItIsCopied() {
        val wire = ReadBufferBuilder().also { literalLine(it, List(200) { 'a'.code }) }
        val read = read(QpackDecoder(0, maxFieldSectionSize = 100), wire.buffer())
        assertIs<QpackSectionRead.TooLarge>(read)
    }

    @Test
    fun aPseudoHeaderAfterARegularFieldKeepsItsPlaceAndIsRefusedByTheRules() {
        // accept-encoding: gzip, deflate (static 31), then :method GET (static 17).
        val wire =
            ReadBufferBuilder().also {
                it.bytes += 0xC0 or 31
                it.bytes += 0xC0 or 17
            }
        val received = decode(QpackDecoder(0), wire.buffer())
        assertEquals(listOf("accept-encoding", ":method"), received.asList().map { it.name })
        val violation = violationOf { Http3MessageRules.request(received) }
        assertIs<Http3Violation.PseudoHeaders.PseudoHeaderAfterRegularField>(violation)
    }

    private fun response(vararg fields: Pair<String, String>): ReceivedSection =
        sectionOf(listOf(QpackHeaderField(":status", "200")) + fields.map { QpackHeaderField(it.first, it.second) })

    @Test
    fun theRulesReadValuesAsOctets() {
        // content-length as a list of agreeing members, with the spaces RFC 9110 allows around a comma.
        assertIs<BodyBound.Exactly>(Http3MessageRules.response(response("content-length" to "5, 5"), 200, "GET"))
        assertIs<Http3Violation.Message.InvalidContentLength>(
            violationOf { Http3MessageRules.response(response("content-length" to "5, 6"), 200, "GET") },
        )
        assertIs<Http3Violation.Message.InvalidContentLength>(
            violationOf { Http3MessageRules.response(response("content-length" to "5x"), 200, "GET") },
        )
        assertIs<Http3Violation.Fields.ConnectionSpecificField>(
            violationOf { Http3MessageRules.response(response("connection" to "close"), 200, "GET") },
        )
        assertIs<Http3Violation.Fields.ConnectionSpecificField>(
            violationOf { Http3MessageRules.response(response("te" to "gzip"), 200, "GET") },
        )
        assertIs<BodyBound.Unbounded>(Http3MessageRules.response(response("te" to "trailers"), 200, "GET"))
    }
}
