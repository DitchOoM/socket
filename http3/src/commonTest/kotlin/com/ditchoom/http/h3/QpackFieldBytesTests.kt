// Third-party notice: THIRD_PARTY_NOTICES/ietf-rfc.md
// Copied by hand from the IETF RFC code components named here: RFC 9204 Appendix A (static table indices 31 and 46) and RFC 7541 Appendix C.4.1 (Huffman-coded www.example.com).
// Code components of an RFC are under the Revised BSD licence (IETF Trust Legal Provisions s.4); the RFC text around them is not copied.
package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.http.FieldList
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.testshared.FixtureBuffers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The static codec reads a field's value as the bytes it is: the section it writes from public [Fields] is the one the
 * String path writes from the same text, its size is exact, and a value that is not UTF-8 or not a field value is refused.
 */
class QpackFieldBytesTests {
    private val head =
        listOf(
            QpackHeaderField(":method", "GET"),
            QpackHeaderField(":scheme", "https"),
            QpackHeaderField(":authority", "example.test"),
            QpackHeaderField(":path", "/item/1"),
        )

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun viaBytes(
        head: List<QpackHeaderField>,
        fields: Fields,
    ): String {
        val size = QpackFieldSectionCodec.wireSizeOf(head, fields)
        val out = FixtureBuffers.allocate(size.bytes)
        QpackFieldSectionCodec.encodeWith(out, head, fields)
        assertEquals(size, out.position(), "the size the byte path reports is the size it writes")
        out.resetForRead()
        return hex(out.drainBytes()).also { out.freeIfNeeded() }
    }

    private fun viaStrings(list: List<QpackHeaderField>): String {
        val size = QpackFieldSectionCodec.wireSize(list, EncodeContext.Empty).min
        val out = FixtureBuffers.allocate(size)
        QpackFieldSectionCodec.encode(out, list, EncodeContext.Empty)
        out.resetForRead()
        return hex(out.drainBytes()).also { out.freeIfNeeded() }
    }

    private fun sameAsStrings(vararg pairs: Pair<String, String>) {
        // Both shapes of Fields: the list this side builds (read in place) and any other (a view of each value).
        val list = head + pairs.map { QpackHeaderField(it.first, it.second) }
        assertEquals(viaStrings(list), viaBytes(head, rawFieldsOf(*pairs)), pairs.joinToString())
        if (pairs.all { (_, v) -> v.all { it in ' '..'~' } && !v.startsWith(' ') && !v.endsWith(' ') }) {
            assertEquals(viaStrings(list), viaBytes(head, fieldsOf(*pairs)), pairs.joinToString())
        }
    }

    @Test
    fun aValueTheStaticTableHoldsIsAnIndexedLineWhoseIndexIsTheTables() {
        // RFC 9204 Appendix A: accept-encoding is 31 ("gzip, deflate, br"), content-type application/json is 46.
        val fields = fieldsOf("accept-encoding" to "gzip, deflate, br", "content-type" to "application/json")
        val out = viaBytes(emptyList(), fields)
        assertEquals("0000" + "df" + "ee", out, "1 1 index(6): 0xC0 | 31 = df, 0xC0 | 46 = ee")
    }

    @Test
    fun everyStaticEntryIsFoundByItsBytesAndOnlyByThem() {
        val buffer = BufferFactory.managed().allocate(256.bytes)
        for (i in 0 until QpackStaticTable.size) {
            val entry = QpackStaticTable.entry(i)
            buffer.resetForWrite()
            for (c in entry.value) buffer.writeByte(c.code.toByte())
            val from = 0
            val to = entry.value.length
            val found = QpackStaticTable.indexOfBytes(entry.name, buffer, from, to)
            assertEquals(QpackStaticTable.findExact(entry.name, entry.value), found, "${entry.name}: ${entry.value}")
            assertEquals(QpackStaticTable.findName(entry.name), QpackStaticTable.indexOfName(entry.name), entry.name)
        }
        assertEquals(-1, QpackStaticTable.indexOfName("x-not-in-the-table"))
        buffer.resetForWrite()
        buffer.writeByte('x'.code.toByte())
        assertEquals(-1, QpackStaticTable.indexOfBytes("content-type", buffer, 0, 1), "a name of the table with a value of none")
        assertEquals(-1, QpackStaticTable.indexOfBytes("x-not-in-the-table", buffer, 0, 1))
        buffer.freeIfNeeded()
    }

    @Test
    fun aValueDiffersFromATableValueByOneOctetOrByLengthIsNotIndexed() {
        sameAsStrings("accept-encoding" to "gzip, deflate, bR")
        sameAsStrings("accept-encoding" to "gzip, deflate, br ")
        sameAsStrings("content-type" to "application/jso")
        sameAsStrings("content-type" to "application/jsonx")
    }

    @Test
    fun aNameInTheTableWithAnyOtherValueIsANameReferenceThenALiteral() {
        sameAsStrings("user-agent" to "ditchoom-socket/5.0")
        sameAsStrings("cookie" to "session=abcdef0123456789")
        sameAsStrings("accept-language" to "en-US")
    }

    @Test
    fun aNameOutsideTheTableIsALiteralNameWhetherItsValueIsHuffmanCodedOrRaw() {
        sameAsStrings("x-request-id" to "0123456789abcdef")
        // Characters whose Huffman codes are long: the raw form is the shorter one, so H=0.
        sameAsStrings("x-raw" to "\u007e\u007e\u007e\u007e")
        sameAsStrings("x-a" to "")
        sameAsStrings("x-wide" to "caf\u00e9 \u4e2d\u6587 \ud83d\ude00")
    }

    @Test
    fun aRawValueIsTheOctetsAndAHuffmanValueIsRfc7541Appendix() {
        // RFC 7541 C.4.1: "www.example.com" Huffman-coded is f1e3 c2e5 f23a 6ba0 ab90 f4ff.
        val fields = fieldsOf("x-h" to "www.example.com")
        val out = viaBytes(emptyList(), fields)
        assertTrue(out.endsWith("8c" + "f1e3c2e5f23a6ba0ab90f4ff"), out)
        // A value Huffman would lengthen is written as it is: H bit clear, then the length and the octets.
        val raw = viaBytes(emptyList(), fieldsOf("x-r" to "~~~~"))
        assertTrue(raw.endsWith("04" + "7e7e7e7e"), raw)
    }

    @Test
    fun theBytePathsSectionDecodesToTheFieldsItWasMadeFrom() {
        val fields =
            rawFieldsOf(
                "user-agent" to "ditchoom-socket/5.0",
                "accept" to "application/json",
                "x-request-id" to "0123456789abcdef",
                "x-wide" to "caf\u00e9 \u4e2d\u6587",
                "x-empty" to "",
            )
        val size = QpackFieldSectionCodec.wireSizeOf(head, fields)
        val out = FixtureBuffers.allocate(size.bytes)
        QpackFieldSectionCodec.encodeWith(out, head, fields)
        out.resetForRead()
        val decoded = QpackFieldSectionCodec.decode(out, DecodeContext.Empty)
        assertEquals(head.map { it.name to it.value } + fields.pairs(), decoded.map { it.name to it.value })
        out.freeIfNeeded()
    }

    private fun octets(vararg bytes: Int): Fields {
        val buffer = BufferFactory.managed().allocate(bytes.size.coerceAtLeast(1).bytes)
        for (b in bytes) buffer.writeByte(b.toByte())
        buffer.resetForRead()
        return object : Fields {
            override val size: Int get() = 1

            override fun name(index: Int): FieldName = FieldName("x-bin")

            override fun value(index: Int): ReadBuffer = buffer.slice()
        }
    }

    private fun refusal(fields: Fields): Http3Violation.Fields.FieldValueFault {
        val e = assertFailsWith<Http3StreamException> { Http3MessageRules.checkSendable(head, fields, request = true) }
        return (e.violation as Http3Violation.Fields.InvalidFieldValue).fault
    }

    /** RFC 9114 section 4.2: a peer refuses the whole message for one of them, so none is sent, in either form a section is made of. */
    @Test
    fun aFieldOfAnHttp11ConnectionIsRefusedBeforeItIsSent() {
        val none = FieldList(BufferFactory.managed())
        val refused =
            listOf(
                "connection" to "close",
                "keep-alive" to "5",
                "proxy-connection" to "close",
                "transfer-encoding" to "chunked",
                "upgrade" to "h2c",
                "te" to "gzip",
            )
        for ((name, value) in refused) {
            val asText =
                assertFailsWith<Http3StreamException>(
                    name,
                ) { Http3MessageRules.checkSendable(head + QpackHeaderField(name, value), none, request = true) }
            assertEquals(Http3Violation.Fields.ConnectionSpecificField(name), asText.violation)
            val fields = FieldList(BufferFactory.managed()).also { it.add(FieldName(name), value) }
            val asOctets = assertFailsWith<Http3StreamException>(name) { Http3MessageRules.checkSendable(head, fields, request = true) }
            assertEquals(Http3Violation.Fields.ConnectionSpecificField(name), asOctets.violation)
        }
        Http3MessageRules.checkSendable(head + QpackHeaderField("te", "trailers"), none, request = true)
    }

    @Test
    fun aValueThatIsNotWellFormedUtf8IsRefusedBeforeItIsSent() {
        val forbidden = Http3Violation.Fields.FieldValueFault.ForbiddenCharacter
        assertEquals(forbidden, refusal(octets(0x61, 0xC0, 0x80)), "an overlong NUL")
        assertEquals(forbidden, refusal(octets(0x61, 0xED, 0xA0, 0x80)), "a surrogate")
        assertEquals(forbidden, refusal(octets(0x61, 0xF4, 0x90, 0x80, 0x80)), "past U+10FFFF")
        assertEquals(forbidden, refusal(octets(0x61, 0xE4, 0xB8)), "cut short")
        assertEquals(forbidden, refusal(octets(0x61, 0x80)), "a continuation with no lead")
        assertEquals(forbidden, refusal(octets(0x61, 0x00)), "a control character")
        assertEquals(forbidden, refusal(octets(0x61, 0x7F)), "DEL")
        assertEquals(Http3Violation.Fields.FieldValueFault.EdgeWhitespace, refusal(octets(0x20, 0x61)))
        assertEquals(Http3Violation.Fields.FieldValueFault.EdgeWhitespace, refusal(octets(0x61, 0x09)))
        // Well-formed multi-byte text passes.
        Http3MessageRules.checkSendable(head, octets(0x63, 0xC3, 0xA9, 0xE4, 0xB8, 0xAD, 0xF0, 0x9F, 0x98, 0x80), request = true)
    }

    @Test
    fun aSectionOverThePeersLimitIsRefusedByTheBytesItsFieldsHold() {
        val fields = fieldsOf("x-a" to "12345")
        // names + values + 32 per field: 3 + 5 + 32 more than the head's.
        val headSize = head.sumOf { qpackEntrySize(it.name, it.value) }
        checkFieldSectionSendable(head, fields, headSize + 40)
        assertFailsWith<Http3StreamException> { checkFieldSectionSendable(head, fields, headSize + 39) }
    }
}
