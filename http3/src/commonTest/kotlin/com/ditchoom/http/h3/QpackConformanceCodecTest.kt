// Third-party notice: THIRD_PARTY_NOTICES/ietf-rfc.md
// Copied by hand from the IETF RFC code components named here: RFC 7541 Appendix C.4 and C.6 (strings and their Huffman coding).
// Code components of an RFC are under the Revised BSD licence (IETF Trust Legal Provisions s.4); the RFC text around them is not copied.
package com.ditchoom.http.h3

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.testshared.FixtureBuffers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * RFC 9204's encoding side against the specification's own numbers, and our encoder against our decoder over real header
 * lists. The decoding side of every one of these is a row of [QpackConformanceTest].
 */
class QpackConformanceCodecTest {
    private fun hexOfBytes(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    /** Required Insert Count and Base as 4.5.1 encodes them: (RIC, Base, MaxEntries) to the prefix's hex. */
    private val prefixes =
        listOf(
            Triple(Triple(0L, 0L, 6L), "0000", "no references: RIC 0, Base 0 (B.1)"),
            Triple(Triple(2L, 0L, 6L), "0381", "B.2: RIC 2 is carried as 3, Base 0 is S=1 with delta 1"),
            Triple(Triple(4L, 4L, 6L), "0500", "B.4: RIC 4 is carried as 5, Base 4 is S=0 with delta 0"),
            Triple(Triple(2L, 5L, 6L), "0303", "Base above RIC: S=0, delta 3"),
            Triple(Triple(4L, 0L, 6L), "0583", "Base 0: S=1, delta RIC - 0 - 1 = 3"),
            // 2 * MaxEntries = 12: the count is carried modulo 12, plus one (4.5.1.1)
            Triple(Triple(11L, 11L, 6L), "0c00", "RIC 11 is carried as 12"),
            Triple(Triple(12L, 12L, 6L), "0100", "RIC 12 wraps to 1"),
            Triple(Triple(13L, 13L, 6L), "0200", "RIC 13 wraps to 2"),
            Triple(Triple(255L, 255L, 128L), "ff0100", "RIC 255 is carried as 256: an 8-bit prefix of 255 and 1 more"),
            Triple(Triple(256L, 256L, 128L), "0100", "RIC 256 wraps to 1 at MaxEntries 128"),
            Triple(Triple(300L, 300L, 128L), "2d00", "RIC 300 is carried as 45"),
        )

    @Test
    fun theFieldSectionPrefixIsEncodedAsTheRfcSaysItIs() {
        for ((args, expected, why) in prefixes) {
            val (ric, base, maxEntries) = args
            val out = FixtureBuffers.allocate(16.bytes)
            QpackFieldSectionPrefix.encode(out, InsertCount(ric), base, maxEntries)
            out.resetForRead()
            assertEquals(expected, hexOfBytes(out.drainBytes()), why)
            out.freeIfNeeded()
        }
    }

    @Test
    fun huffmanStringsAreEncodedAsRfc7541AppendixCSaysTheyAre() {
        for ((text, coded) in huffmanVectorsOfRfc7541) {
            val out = FixtureBuffers.allocate(64.bytes)
            QpackHuffman.encode(out, text)
            out.resetForRead()
            assertEquals(coded, hexOfBytes(out.drainBytes()), text)
            assertEquals(coded.length / 2, QpackHuffman.huffmanByteLength(text), text)
            out.freeIfNeeded()
        }
    }

    @Test
    fun theStaticTableIsExactlyAppendixA() {
        assertEquals(99, QpackStaticTable.size)
        for ((index, name, value) in rfcStaticTable) {
            assertEquals(
                QpackHeaderField(name, value),
                QpackStaticTable.entry(index),
                "index $index",
            )
        }
        // Lookups the encoder makes: the lowest index of an exact match, and of a name.
        assertEquals(17, QpackStaticTable.findExact(":method", "GET"))
        assertEquals(15, QpackStaticTable.findName(":method"))
        assertEquals(null, QpackStaticTable.findExact(":method", "PATCH"))
    }

    /**
     * Our encoder's sections and instructions, put through the wire codecs both ways, decode on our decoder to the header
     * lists that went in, at every table size, blocked-stream limit and acknowledgment mode of the corpus: the netbsd and
     * draft-example header lists of qpackers/qifs (the facebook lists are the JVM corpus test's). Immediate acknowledgment
     * sends the decoder stream's instruction before the next section is encoded; deferred holds all of them to the end.
     */
    @Test
    fun ourEncoderOutputDecodesOnOurDecoderAtEveryConfiguration() {
        val lists = parseQif(qifSources.getValue("netbsd")) + parseQif(qifSources.getValue("draft-examples"))
        assertTrue(lists.size > 10)
        val pool = BufferPool(threadingMode = ThreadingMode.SingleThreaded, factory = FixtureBuffers)
        var configurations = 0
        for (capacity in listOf(0L, 256L, 512L, 4096L)) {
            for (blocked in listOf(0L, 100L)) {
                for (immediate in listOf(true, false)) {
                    configurations++
                    val encoder = QpackEncoder(capacity.bytes, blocked)
                    val decoder = QpackDecoder(capacity, maxBlockedStreams = blocked)
                    val owed = ArrayList<QpackDecoderInstruction>()
                    val toEncoder = RecordingQpackDecoderStream()
                    var inserted = 0L

                    fun deliverDecoderStream() {
                        for (instruction in toEncoder.written.drop(owed.size)) owed += instruction
                        for (instruction in owed) {
                            val wire = FixtureBuffers.allocate(16.bytes)
                            QpackDecoderInstructionCodec.encode(wire, instruction)
                            wire.resetForRead()
                            encoder.receive(QpackDecoderInstructionCodec.decode(wire))
                            wire.freeIfNeeded()
                        }
                        owed.clear()
                        toEncoder.written.clear()
                    }

                    fun flush() =
                        encoder.sendInstructions { instruction ->
                            val wire = FixtureBuffers.allocate(512.bytes)
                            QpackEncoderInstructionCodec.encode(wire, instruction)
                            wire.resetForRead()
                            decoder.receive(QpackEncoderInstructionCodec.decode(wire, null))
                            wire.freeIfNeeded()
                            inserted = decoder.insertCount.value
                        }

                    encoder.setCapacity(capacity.bytes)
                    flush()
                    for ((i, list) in lists.withIndex()) {
                        val fields = list.map { line -> QpackHeaderField(line.substringBefore(": "), line.substringAfter(": ")) }
                        val section = encoder.encodeSection(fields, Http3StreamId(4L * i), pool)
                        flush()
                        immediate { toEncoder.reportInsertsUpTo(decoder.insertCount) }
                        val read = decoder.read(section.payload, null)
                        section.payload.freeIfNeeded()
                        val got =
                            when (read) {
                                is QpackSectionRead.Fields -> read.fields
                                else -> error("expected fields, was $read (capacity $capacity blocked $blocked immediate $immediate)")
                            }
                        assertEquals(fields, got, "list $i at capacity $capacity, $blocked blocked, immediate $immediate")
                        if (read.requiredInsertCount > InsertCount.ZERO) {
                            immediate { toEncoder.acknowledgeSection(StreamSections(Http3StreamId(4L * i)), read.requiredInsertCount) }
                        }
                        if (immediate) deliverDecoderStream()
                    }
                    deliverDecoderStream()
                    assertEquals(0, encoder.outstandingStreams, "every section acknowledged at capacity $capacity, $blocked blocked")
                    if (capacity == 0L) assertEquals(0L, inserted, "a table of capacity 0 takes no insertion")
                    if (capacity >= 4096L && blocked > 0) assertTrue(inserted > 0, "a table of $capacity bytes is used")
                }
            }
        }
        assertEquals(16, configurations)
        pool.trim()
    }
}

/** RFC 7541 Appendix C.4 / C.6 strings and their Huffman code, the code RFC 9204 4.1.2 uses. */
internal val huffmanVectorsOfRfc7541 =
    listOf(
        "www.example.com" to "f1e3c2e5f23a6ba0ab90f4ff",
        "no-cache" to "a8eb10649cbf",
        "custom-key" to "25a849e95ba97d7f",
        "custom-value" to "25a849e95bb8e8b4bf",
        "302" to "6402",
        "private" to "aec3771a4b",
        "Mon, 21 Oct 2013 20:13:21 GMT" to "d07abe941054d444a8200595040b8166e082a62d1bff",
        "https://www.example.com" to "9d29ad171863c78f0b97c8e9ae82ae43d3",
    )
