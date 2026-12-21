// Third-party notice: THIRD_PARTY_NOTICES/ietf-rfc.md
// Copied by hand from the IETF RFC code components named here: RFC 9204 (QPACK) Appendix B examples and Appendix A static table, and the Huffman code of RFC 7541 Appendix B.
// Code components of an RFC are under the Revised BSD licence (IETF Trust Legal Provisions s.4); the RFC text around them is not copied.
package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Split
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script
import com.ditchoom.testshared.FixtureBuffers
import kotlin.test.AfterTest

// --- hex builders: the rows are written as bytes, the way the RFC prints them -------------------------------------------

private fun hex2(v: Int) = (v and 0xFF).toString(16).padStart(2, '0')

/** An RFC 7541 5.1 prefixed integer: [flags] in the bits above the [prefix] bits, then [value]. */
internal fun qint(
    prefix: Int,
    flags: Int,
    value: Long,
): String {
    val max = (1L shl prefix) - 1
    if (value < max) return hex2(flags or value.toInt())
    val out = StringBuilder(hex2(flags or max.toInt()))
    var rest = value - max
    while (rest >= 0x80) {
        out.append(hex2(((rest and 0x7F) or 0x80).toInt()))
        rest = rest shr 7
    }
    return out.append(hex2(rest.toInt())).toString()
}

private fun ascii(s: String) = s.map { hex2(it.code) }.joinToString("")

/** A string literal, not Huffman coded, whose length takes a [prefix]-bit integer under [flags]. */
private fun plain(
    s: String,
    prefix: Int,
    flags: Int,
) = qint(prefix, flags, s.length.toLong()) + ascii(s)

/** A string literal whose Huffman-coded octets are [codedHex], the H bit set. */
private fun huff(
    codedHex: String,
    prefix: Int,
    flags: Int,
) = qint(prefix, flags or (1 shl prefix), (codedHex.length / 2).toLong()) + codedHex

/** Insert With Literal Name (RFC 9204 4.3.3). */
private fun insertLiteral(
    name: String,
    value: String,
) = plain(name, 5, 0x40) + plain(value, 7, 0)

/** Set Dynamic Table Capacity (4.3.1). */
private fun setCapacity(n: Long) = qint(5, 0x20, n)

/** Insert With Name Reference (4.3.2). */
private fun insertNameRef(
    static: Boolean,
    index: Long,
    value: String,
) = qint(6, if (static) 0xC0 else 0x80, index) + plain(value, 7, 0)

/** The prefix of a field section (4.5.1): Required Insert Count wrapped at [maxEntries], Base against it. */
private fun prefix(
    ric: Long,
    base: Long,
    maxEntries: Long,
): String {
    val enc = if (ric == 0L) 0L else ric % (2 * maxEntries) + 1
    val delta = if (base >= ric) qint(7, 0, base - ric) else qint(7, 0x80, ric - base - 1)
    return qint(8, 0, enc) + delta
}

private const val INDEXED_RELATIVE = 0x80

private fun indexedRelative(i: Long) = qint(6, INDEXED_RELATIVE, i)

private fun indexedStatic(i: Long) = qint(6, 0xC0, i)

private fun indexedPost(i: Long) = qint(4, 0x10, i)

private fun nameRelative(
    i: Long,
    value: String,
) = qint(4, 0x40, i) + plain(value, 7, 0)

private fun namePost(
    i: Long,
    value: String,
) = qint(3, 0x00, i) + plain(value, 7, 0)

private fun literalLiteral(
    name: String,
    value: String,
) = plain(name, 3, 0x20) + plain(value, 7, 0)

private fun f(
    name: String,
    value: String,
) = "$name: $value"

internal class QpackRow(
    val id: CaseId,
    val role: Role,
    val maxCapacity: Long,
    val maxBlocked: Long,
    val plan: List<QpackOp>,
    val stream: String,
    val verdict: QpackVerdict,
) {
    enum class Role { Decoder, Encoder }
}

private fun ran(vararg events: QpackEvent): QpackVerdict = QpackVerdict.Ran(events.toList())

private fun refused(
    code: Long,
    rule: String,
    vararg events: QpackEvent,
): QpackVerdict = QpackVerdict.Refused(code, rule, events.toList())

private const val DECOMPRESSION = Http3ErrorCode.QPACK_DECOMPRESSION_FAILED
private const val ENCODER_STREAM = Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR
private const val DECODER_STREAM = Http3ErrorCode.QPACK_DECODER_STREAM_ERROR

private fun id(
    section: String,
    rule: String,
) = CaseId.Rfc(9204, section, rule)

private class Rows {
    val rows = ArrayList<QpackRow>()

    /** A decoder row. [encoderStream] is the whole encoder stream (cut by the split), delivered at [QpackOp.EncoderStream]. */
    fun decoder(
        section: String,
        rule: String,
        encoderStream: String = "",
        maxCapacity: Long = 4096,
        maxBlocked: Long = 100,
        plan: List<QpackOp>,
        verdict: QpackVerdict,
    ) {
        rows += QpackRow(id(section, rule), QpackRow.Role.Decoder, maxCapacity, maxBlocked, plan, encoderStream, verdict)
    }

    /** An encoder row. [decoderStream] is the whole decoder stream, delivered at [QpackOp.DecoderStream]. */
    fun encoder(
        section: String,
        rule: String,
        decoderStream: String,
        peerMaxCapacity: Long = 4096,
        peerMaxBlocked: Long = 100,
        plan: List<QpackOp>,
        verdict: QpackVerdict,
    ) {
        rows += QpackRow(id(section, rule), QpackRow.Role.Encoder, peerMaxCapacity, peerMaxBlocked, plan, decoderStream, verdict)
    }
}

private fun Rows.appendixB() {
    val capacity220 = "3fbd01"
    val authority = "c00f" + ascii("www.example.com")
    val path = "c10c" + ascii("/sample/path")
    val encoderB2 = capacity220 + authority + path
    val sectionB2 = "0381" + "10" + "11"
    val customKey = "4a" + ascii("custom-key") + "0c" + ascii("custom-value")
    val sectionB4 = "0500" + "80" + "c1" + "81"
    val b5 = "810d" + ascii("custom-value2")

    decoder(
        "B.1",
        "literal field line with name reference",
        maxCapacity = 220,
        plan = listOf(QpackOp.Section(0, "0000510b" + ascii("/index.html"))),
        verdict = ran(QpackEvent.Fields(0, lines(":path" to "/index.html")), QpackEvent.Known(0)),
    )
    decoder(
        "B.2",
        "dynamic table: inserts, then a section with post-base references, acknowledged",
        encoderStream = encoderB2,
        maxCapacity = 220,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(4, sectionB2)),
        verdict =
            ran(
                QpackEvent.Inserted(2),
                QpackEvent.Fields(4, lines(":authority" to "www.example.com", ":path" to "/sample/path")),
                QpackEvent.Told("84"),
                QpackEvent.Known(2),
            ),
    )
    decoder(
        "B.3",
        "speculative insert, acknowledged by an Insert Count Increment",
        encoderStream = encoderB2 + customKey,
        maxCapacity = 220,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(4, sectionB2)),
        verdict =
            ran(
                QpackEvent.Inserted(3),
                QpackEvent.Fields(4, lines(":authority" to "www.example.com", ":path" to "/sample/path")),
                QpackEvent.Told("84"),
                QpackEvent.Known(3),
            ),
    )
    decoder(
        "B.4",
        "duplicate; the section is cancelled before the encoder stream arrives",
        encoderStream = encoderB2 + customKey + "02",
        maxCapacity = 220,
        plan = listOf(QpackOp.Section(8, sectionB4), QpackOp.Cancel(8), QpackOp.EncoderStream),
        verdict =
            ran(
                QpackEvent.Blocked(8, 4, 1),
                QpackEvent.Told("48"),
                QpackEvent.Inserted(4),
                QpackEvent.Known(4),
            ),
    )
    decoder(
        "B.4",
        "duplicate, then the section that references it",
        encoderStream = encoderB2 + customKey + "02",
        maxCapacity = 220,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(8, sectionB4)),
        verdict =
            ran(
                QpackEvent.Inserted(4),
                QpackEvent.Fields(8, lines(":authority" to "www.example.com", ":path" to "/", "custom-key" to "custom-value")),
                QpackEvent.Told("88"),
                QpackEvent.Known(4),
            ),
    )
    decoder(
        "B.5",
        "insert with a dynamic name reference evicts the oldest entry",
        encoderStream = encoderB2 + customKey + "02" + b5,
        maxCapacity = 220,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(12, "0600" + "80" + "81")),
        verdict =
            ran(
                QpackEvent.Inserted(5),
                QpackEvent.Fields(12, lines("custom-key" to "custom-value2", ":authority" to "www.example.com")),
                QpackEvent.Told("8c"),
                QpackEvent.Known(5),
            ),
    )
}

private fun Rows.staticTable() {
    for ((index, name, value) in rfcStaticTable) {
        decoder(
            "A",
            "static index $index",
            maxCapacity = 0,
            plan = listOf(QpackOp.Section(0, "0000" + indexedStatic(index.toLong()))),
            verdict = ran(QpackEvent.Fields(0, lines(name to value)), QpackEvent.Known(0)),
        )
    }
    decoder(
        "A",
        "static index 99 is past the table",
        maxCapacity = 0,
        plan = listOf(QpackOp.Section(0, "0000" + indexedStatic(99))),
        verdict = refused(DECOMPRESSION, "QpackDecompressionFailed"),
    )
    decoder(
        "4.5.4",
        "literal with a static name reference (index 1) and its value",
        maxCapacity = 0,
        plan = listOf(QpackOp.Section(0, "0000" + qint(4, 0x50, 1) + plain("/x", 7, 0))),
        verdict = ran(QpackEvent.Fields(0, lines(":path" to "/x")), QpackEvent.Known(0)),
    )
    decoder(
        "4.5.4",
        "literal with a static name reference past the table",
        maxCapacity = 0,
        plan = listOf(QpackOp.Section(0, "0000" + qint(4, 0x50, 99) + plain("x", 7, 0))),
        verdict = refused(DECOMPRESSION, "QpackDecompressionFailed"),
    )
}

private fun Rows.huffman() {
    for ((text, coded) in huffmanVectorsOfRfc7541) {
        decoder(
            "4.1.2",
            "Huffman string \"$text\"",
            maxCapacity = 0,
            plan = listOf(QpackOp.Section(0, "0000" + plain("n", 3, 0x20) + huff(coded, 7, 0))),
            verdict = ran(QpackEvent.Fields(0, lines("n" to text)), QpackEvent.Known(0)),
        )
        decoder(
            "4.1.2",
            "Huffman name \"$text\"",
            maxCapacity = 0,
            plan = listOf(QpackOp.Section(0, "0000" + huff(coded, 3, 0x20) + plain("v", 7, 0))),
            verdict = ran(QpackEvent.Fields(0, lines(text to "v")), QpackEvent.Known(0)),
        )
    }
    val bad =
        listOf(
            "the EOS symbol inside a string" to "ffffffff",
            "padding of more than 7 bits" to "1fff",
            "padding that is not the most significant bits of EOS" to "18",
        )
    for ((rule, coded) in bad) {
        decoder(
            "4.1.2",
            "Huffman: $rule is a decoding error",
            maxCapacity = 0,
            plan = listOf(QpackOp.Section(0, "0000" + plain("n", 3, 0x20) + huff(coded, 7, 0))),
            verdict = refused(DECOMPRESSION, "QpackDecompressionFailed"),
        )
        decoder(
            "4.3.2",
            "Huffman on the encoder stream: $rule is an encoder stream error",
            encoderStream = setCapacity(4096) + qint(6, 0xC0, 1) + huff(coded, 7, 0),
            plan = listOf(QpackOp.EncoderStream),
            verdict = refused(ENCODER_STREAM, "MalformedQpackInstruction"),
        )
    }
    decoder(
        "4.1.2",
        "Huffman \"a\" with its 3 bits of padding",
        maxCapacity = 0,
        plan = listOf(QpackOp.Section(0, "0000" + plain("n", 3, 0x20) + huff("1f", 7, 0))),
        verdict = ran(QpackEvent.Fields(0, lines("n" to "a")), QpackEvent.Known(0)),
    )
}

private fun entries(n: Int) = (0 until n).joinToString("") { insertLiteral("n$it", "v") }

private fun Rows.dynamicTable() {
    val cap = setCapacity(4096)
    decoder(
        "4.3.2",
        "insert with a static name reference",
        encoderStream = cap + insertNameRef(true, 1, "/a"),
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(1, 1, 128) + indexedRelative(0))),
        verdict = ran(QpackEvent.Inserted(1), QpackEvent.Fields(0, lines(":path" to "/a")), QpackEvent.Told("80"), QpackEvent.Known(1)),
    )
    decoder(
        "4.3.2",
        "insert with a dynamic name reference (relative to the latest insertion)",
        encoderStream = cap + insertLiteral("k", "1") + insertNameRef(false, 0, "2"),
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(2, 2, 128) + indexedRelative(0) + indexedRelative(1))),
        verdict =
            ran(
                QpackEvent.Inserted(2),
                QpackEvent.Fields(0, lines("k" to "2", "k" to "1")),
                QpackEvent.Told("80"),
                QpackEvent.Known(2),
            ),
    )
    decoder(
        "4.3.4",
        "duplicate copies an entry to the head",
        encoderStream = cap + insertLiteral("a", "1") + insertLiteral("b", "2") + "01",
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(3, 3, 128) + indexedRelative(0))),
        verdict = ran(QpackEvent.Inserted(3), QpackEvent.Fields(0, lines("a" to "1")), QpackEvent.Told("80"), QpackEvent.Known(3)),
    )
    decoder(
        "4.3.1",
        "capacity zero, set to 4096, then an insert fits",
        encoderStream = setCapacity(0) + cap + insertLiteral("a", "1"),
        plan = listOf(QpackOp.EncoderStream),
        verdict = ran(QpackEvent.Inserted(1), QpackEvent.Known(1)),
    )
    decoder(
        "3.2.2",
        "an insertion that overflows the capacity evicts the oldest entry; the evicted one cannot be referenced",
        encoderStream = setCapacity(100) + insertLiteral("a", "1") + insertLiteral("b", "2") + insertLiteral("c", "3"),
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(3, 3, 128) + indexedRelative(2))),
        verdict = refused(DECOMPRESSION, "QpackDecompressionFailed", QpackEvent.Inserted(3)),
    )
    decoder(
        "3.2.2",
        "an insertion that overflows the capacity evicts the oldest entry; the others stay",
        encoderStream = setCapacity(100) + insertLiteral("a", "1") + insertLiteral("b", "2") + insertLiteral("c", "3"),
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(3, 3, 128) + indexedRelative(1))),
        verdict = ran(QpackEvent.Inserted(3), QpackEvent.Fields(0, lines("b" to "2")), QpackEvent.Told("80"), QpackEvent.Known(3)),
    )
    decoder(
        "4.3.1",
        "lowering the capacity evicts what no longer fits",
        encoderStream = cap + insertLiteral("a", "1") + insertLiteral("b", "2") + setCapacity(40),
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(2, 2, 128) + indexedRelative(1))),
        verdict = refused(DECOMPRESSION, "QpackDecompressionFailed", QpackEvent.Inserted(2)),
    )
    decoder(
        "4.3.1",
        "set capacity above the maximum the decoder advertised is an encoder stream error",
        encoderStream = setCapacity(221),
        maxCapacity = 220,
        plan = listOf(QpackOp.EncoderStream),
        verdict = refused(ENCODER_STREAM, "QpackSetCapacityExceedsMax"),
    )
    decoder(
        "4.3.1",
        "set capacity to exactly the advertised maximum",
        encoderStream = setCapacity(220),
        maxCapacity = 220,
        plan = listOf(QpackOp.EncoderStream),
        verdict = ran(QpackEvent.Inserted(0), QpackEvent.Known(0)),
    )
    decoder(
        "4.3.1",
        "set capacity above a maximum of zero is an encoder stream error",
        encoderStream = setCapacity(1),
        maxCapacity = 0,
        plan = listOf(QpackOp.EncoderStream),
        verdict = refused(ENCODER_STREAM, "QpackSetCapacityExceedsMax"),
    )
    decoder(
        "3.2.2",
        "an entry larger than the capacity is an encoder stream error",
        encoderStream = setCapacity(40) + insertLiteral("a", "123456789"),
        plan = listOf(QpackOp.EncoderStream),
        verdict = refused(ENCODER_STREAM, "QpackInsertExceedsCapacity"),
    )
    decoder(
        "3.2.2",
        "an insert with the table at capacity zero is an encoder stream error",
        encoderStream = insertLiteral("a", "1"),
        plan = listOf(QpackOp.EncoderStream),
        verdict = refused(ENCODER_STREAM, "QpackInsertExceedsCapacity"),
    )
    decoder(
        "4.3.4",
        "duplicate of an entry that does not exist is an encoder stream error",
        encoderStream = cap + "00",
        plan = listOf(QpackOp.EncoderStream),
        verdict = refused(ENCODER_STREAM, "QpackEncoderRelativeIndexMissing"),
    )
    decoder(
        "4.3.4",
        "duplicate of an entry past the oldest is an encoder stream error",
        encoderStream = cap + insertLiteral("a", "1") + "01",
        plan = listOf(QpackOp.EncoderStream),
        verdict = refused(ENCODER_STREAM, "QpackEncoderRelativeIndexMissing"),
    )
    decoder(
        "4.3.2",
        "insert with a dynamic name reference to an entry that does not exist is an encoder stream error",
        encoderStream = cap + insertNameRef(false, 0, "v"),
        plan = listOf(QpackOp.EncoderStream),
        verdict = refused(ENCODER_STREAM, "QpackEncoderRelativeIndexMissing"),
    )
    decoder(
        "4.3.2",
        "insert with a static name reference past the table is an encoder stream error",
        encoderStream = cap + insertNameRef(true, 99, "v"),
        plan = listOf(QpackOp.EncoderStream),
        verdict = refused(ENCODER_STREAM, "QpackStaticNameIndexOutOfRange"),
    )
    decoder(
        "4.2",
        "the encoder stream ends in the middle of an instruction: a closed critical stream",
        encoderStream = cap + insertLiteral("abc", "value").dropLast(2),
        plan = listOf(QpackOp.EncoderStream),
        verdict = refused(Http3ErrorCode.CLOSED_CRITICAL_STREAM, "QpackInstructionTruncated"),
    )
    decoder(
        "4.3",
        "an unterminated integer on the encoder stream is an encoder stream error",
        encoderStream = "3f" + "ff".repeat(11),
        plan = listOf(QpackOp.EncoderStream),
        verdict = refused(ENCODER_STREAM, "MalformedQpackInstruction"),
    )
    decoder(
        "4.3.3",
        "insert with a literal name: the entry is referenced by an indexed field line",
        encoderStream = cap + insertLiteral("custom", "x"),
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(1, 1, 128) + indexedRelative(0))),
        verdict = ran(QpackEvent.Inserted(1), QpackEvent.Fields(0, lines("custom" to "x")), QpackEvent.Told("80"), QpackEvent.Known(1)),
    )
}

private fun Rows.requiredInsertCountAndBase() {
    val cap = setCapacity(4096)
    // MaxEntries = 4096 / 32 = 128, so the Required Insert Count is carried modulo 2 * 128 = 256 (4.5.1.1).
    for (inserted in listOf(255, 256, 257, 300)) {
        decoder(
            "4.5.1.1",
            "Required Insert Count $inserted is carried as ${inserted % 256 + 1} and reconstructed after $inserted insertions",
            encoderStream = cap + entries(inserted),
            plan =
                listOf(
                    QpackOp.EncoderStream,
                    QpackOp.Section(0, prefix(inserted.toLong(), inserted.toLong(), 128) + indexedRelative(0)),
                ),
            verdict =
                ran(
                    QpackEvent.Inserted(inserted.toLong()),
                    QpackEvent.Fields(0, lines("n${inserted - 1}" to "v")),
                    QpackEvent.Told(hex2(0x80)),
                    QpackEvent.Known(inserted.toLong()),
                ),
        )
    }
    decoder(
        "4.5.1.1",
        "a Required Insert Count below the insert count, wrapped, is reconstructed below it",
        encoderStream = cap + entries(300),
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(251, 251, 128) + indexedRelative(0))),
        verdict =
            ran(
                QpackEvent.Inserted(300),
                QpackEvent.Fields(0, lines("n250" to "v")),
                QpackEvent.Told(hex2(0x80)),
                QpackEvent.Known(300),
            ),
    )
    decoder(
        "4.5.1.1",
        "an encoded Required Insert Count above 2 * MaxEntries is a decompression failure",
        encoderStream = cap + insertLiteral("a", "1"),
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, qint(8, 0, 257) + "00")),
        verdict = refused(DECOMPRESSION, "QpackDecompressionFailed", QpackEvent.Inserted(1)),
    )
    decoder(
        "4.5.1.1",
        "a nonzero Required Insert Count with the dynamic table disabled is a decompression failure",
        maxCapacity = 0,
        plan = listOf(QpackOp.Section(0, "0100")),
        verdict = refused(DECOMPRESSION, "QpackDecompressionFailed"),
    )
    decoder(
        "4.5.1.1",
        "Required Insert Count zero: no reference to the dynamic table, the Base is the insert count",
        encoderStream = cap + insertLiteral("a", "1"),
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, "0000" + indexedStatic(17))),
        verdict = ran(QpackEvent.Inserted(1), QpackEvent.Fields(0, lines(":method" to "GET")), QpackEvent.Known(1)),
    )
    // Base (4.5.1.2): S = 0 puts Base at RIC + delta, S = 1 at RIC - delta - 1.
    val two = cap + insertLiteral("a", "1") + insertLiteral("b", "2")
    decoder(
        "4.5.1.2",
        "S=0: a Base above the Required Insert Count reaches back by a larger relative index",
        encoderStream = two,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(2, 3, 128) + indexedRelative(2))),
        verdict = ran(QpackEvent.Inserted(2), QpackEvent.Fields(0, lines("a" to "1")), QpackEvent.Told("80"), QpackEvent.Known(2)),
    )
    decoder(
        "4.5.1.2",
        "S=0: a Base above the Required Insert Count cannot reach the entry at the Required Insert Count",
        encoderStream = two,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(2, 3, 128) + indexedRelative(0))),
        verdict = refused(DECOMPRESSION, "QpackDecompressionFailed", QpackEvent.Inserted(2)),
    )
    decoder(
        "4.5.1.2",
        "S=1: a Base below the Required Insert Count, with a post-Base index",
        encoderStream = two,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(2, 1, 128) + indexedRelative(0) + indexedPost(0))),
        verdict =
            ran(
                QpackEvent.Inserted(2),
                QpackEvent.Fields(0, lines("a" to "1", "b" to "2")),
                QpackEvent.Told("80"),
                QpackEvent.Known(2),
            ),
    )
    decoder(
        "4.5.1.2",
        "S=1: a Base that would be negative is a decompression failure",
        encoderStream = two,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, qint(8, 0, 3) + qint(7, 0x80, 2))),
        verdict = refused(DECOMPRESSION, "QpackDecompressionFailed", QpackEvent.Inserted(2)),
    )
    decoder(
        "4.5.1.2",
        "S=1: Base zero, the largest delta there is",
        encoderStream = two,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(2, 0, 128) + indexedPost(0) + indexedPost(1))),
        verdict =
            ran(
                QpackEvent.Inserted(2),
                QpackEvent.Fields(0, lines("a" to "1", "b" to "2")),
                QpackEvent.Told("80"),
                QpackEvent.Known(2),
            ),
    )
    // Post-Base (4.5.3, 4.5.5).
    decoder(
        "4.5.3",
        "post-Base index beyond the Required Insert Count is a decompression failure",
        encoderStream = two,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(2, 0, 128) + indexedPost(2))),
        verdict = refused(DECOMPRESSION, "QpackDecompressionFailed", QpackEvent.Inserted(2)),
    )
    decoder(
        "4.5.5",
        "literal with a post-Base name reference",
        encoderStream = two,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(2, 0, 128) + namePost(1, "x"))),
        verdict = ran(QpackEvent.Inserted(2), QpackEvent.Fields(0, lines("b" to "x")), QpackEvent.Told("80"), QpackEvent.Known(2)),
    )
    decoder(
        "4.5.5",
        "literal with a post-Base name reference beyond the Required Insert Count is a decompression failure",
        encoderStream = two,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(2, 0, 128) + namePost(2, "x"))),
        verdict = refused(DECOMPRESSION, "QpackDecompressionFailed", QpackEvent.Inserted(2)),
    )
    decoder(
        "4.5.4",
        "literal with a dynamic name reference, relative to the Base",
        encoderStream = two,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(2, 2, 128) + nameRelative(1, "x"))),
        verdict = ran(QpackEvent.Inserted(2), QpackEvent.Fields(0, lines("a" to "x")), QpackEvent.Told("80"), QpackEvent.Known(2)),
    )
    decoder(
        "4.5.6",
        "literal with a literal name",
        maxCapacity = 0,
        plan = listOf(QpackOp.Section(0, "0000" + literalLiteral("x-n", "x-v"))),
        verdict = ran(QpackEvent.Fields(0, lines("x-n" to "x-v")), QpackEvent.Known(0)),
    )
    decoder(
        "2.2.3",
        "an indexed field line below the Base that reaches an entry at or past the Required Insert Count is a decompression failure",
        encoderStream = two,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(0, prefix(1, 2, 128) + indexedRelative(0))),
        verdict = refused(DECOMPRESSION, "QpackDecompressionFailed", QpackEvent.Inserted(2)),
    )
}

private fun Rows.sectionErrors() {
    decoder(
        "2.2",
        "a section cut inside its prefix is a decompression failure",
        maxCapacity = 0,
        plan = listOf(QpackOp.Section(0, "00")),
        verdict = refused(DECOMPRESSION, "QpackDecompressionFailed"),
    )
    decoder(
        "2.2",
        "a section cut inside an integer is a decompression failure",
        maxCapacity = 0,
        plan = listOf(QpackOp.Section(0, "0000" + "ff")),
        verdict = refused(DECOMPRESSION, "QpackDecompressionFailed"),
    )
    decoder(
        "2.2",
        "a section cut inside a string literal is a decompression failure",
        maxCapacity = 0,
        plan = listOf(QpackOp.Section(0, "0000" + "51" + "0b" + ascii("/index"))),
        verdict = refused(DECOMPRESSION, "QpackDecompressionFailed"),
    )
    decoder(
        "2.2",
        "a dynamic reference with an empty table is a decompression failure",
        plan = listOf(QpackOp.Section(0, "0000" + indexedRelative(0))),
        verdict = refused(DECOMPRESSION, "QpackDecompressionFailed"),
    )
    decoder(
        "4.5.2",
        "an empty section is no field lines",
        maxCapacity = 0,
        plan = listOf(QpackOp.Section(0, "0000")),
        verdict = ran(QpackEvent.Fields(0, emptyList()), QpackEvent.Known(0)),
    )
}

private fun Rows.blockedStreams() {
    val cap = setCapacity(4096)
    val one = cap + insertLiteral("a", "1")
    val section = prefix(1, 1, 128) + indexedRelative(0)
    decoder(
        "2.1.2",
        "a section ahead of its insertion waits, then is read when the insertion arrives",
        encoderStream = one,
        plan = listOf(QpackOp.Section(0, section), QpackOp.EncoderStream),
        verdict =
            ran(
                QpackEvent.Blocked(0, 1, 1),
                QpackEvent.Resumed(0, lines("a" to "1")),
                QpackEvent.Told("80"),
                QpackEvent.Inserted(1),
                QpackEvent.Known(1),
            ),
    )
    decoder(
        "2.1.2",
        "more blocked streams than the limit is QPACK_DECOMPRESSION_FAILED",
        maxBlocked = 1,
        plan = listOf(QpackOp.Section(0, section), QpackOp.Section(4, section)),
        verdict = refused(DECOMPRESSION, "QpackBlockedStreamsExceeded", QpackEvent.Blocked(0, 1, 1)),
    )
    decoder(
        "2.1.2",
        "a limit of zero allows no blocked stream",
        maxBlocked = 0,
        plan = listOf(QpackOp.Section(0, section)),
        verdict = refused(DECOMPRESSION, "QpackBlockedStreamsExceeded"),
    )
    decoder(
        "2.1.2",
        "exactly the limit of blocked streams is allowed",
        encoderStream = one,
        maxBlocked = 2,
        plan = listOf(QpackOp.Section(0, section), QpackOp.Section(4, section), QpackOp.EncoderStream),
        verdict =
            ran(
                QpackEvent.Blocked(0, 1, 1),
                QpackEvent.Blocked(4, 1, 2),
                QpackEvent.Resumed(0, lines("a" to "1")),
                QpackEvent.Told("80"),
                QpackEvent.Resumed(4, lines("a" to "1")),
                QpackEvent.Told("84"),
                QpackEvent.Inserted(1),
                QpackEvent.Known(1),
            ),
    )
    decoder(
        "2.1.2",
        "a cancelled blocked stream gives its place back",
        maxBlocked = 1,
        plan = listOf(QpackOp.Section(0, section), QpackOp.Cancel(0), QpackOp.Section(4, section)),
        verdict = ran(QpackEvent.Blocked(0, 1, 1), QpackEvent.Told("40"), QpackEvent.Blocked(4, 1, 1), QpackEvent.Known(0)),
    )
    decoder(
        "4.4.2",
        "a cancelled blocked section never resumes, and the encoder is told",
        encoderStream = one,
        plan = listOf(QpackOp.Section(0, section), QpackOp.Cancel(0), QpackOp.EncoderStream),
        verdict =
            ran(
                QpackEvent.Blocked(0, 1, 1),
                QpackEvent.Told("40"),
                QpackEvent.Inserted(1),
                QpackEvent.Known(1),
            ),
    )
}

private fun Rows.decoderStream() {
    val cap = setCapacity(4096)
    val two = cap + insertLiteral("a", "1") + insertLiteral("b", "2")
    decoder(
        "4.4.1",
        "a section with references is acknowledged on its stream (Section Acknowledgment)",
        encoderStream = two,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(64, prefix(2, 2, 128) + indexedRelative(0))),
        verdict = ran(QpackEvent.Inserted(2), QpackEvent.Fields(64, lines("b" to "2")), QpackEvent.Told("c0"), QpackEvent.Known(2)),
    )
    decoder(
        "4.4.1",
        "a section without references is not acknowledged",
        encoderStream = two,
        plan = listOf(QpackOp.EncoderStream, QpackOp.Section(4, "0000" + indexedStatic(17))),
        verdict = ran(QpackEvent.Inserted(2), QpackEvent.Fields(4, lines(":method" to "GET")), QpackEvent.Known(2)),
    )
    decoder(
        "4.4.2",
        "abandoning a stream is told as a Stream Cancellation",
        plan = listOf(QpackOp.Cancel(4)),
        verdict = ran(QpackEvent.Told("44"), QpackEvent.Known(0)),
    )
    decoder(
        "4.4.2",
        "Stream Cancellation of a stream above 63 takes a continued integer",
        plan = listOf(QpackOp.Cancel(100)),
        verdict = ran(QpackEvent.Told("7f25"), QpackEvent.Known(0)),
    )
    decoder(
        "4.4.3",
        "insertions are told as Insert Count Increments that never exceed the insert count and never repeat what a Section Acknowledgment covered",
        encoderStream = two,
        plan = listOf(QpackOp.EncoderStream),
        verdict = ran(QpackEvent.Inserted(2), QpackEvent.Known(2)),
    )
}

/** Our encoder, handed the peer's decoder stream (RFC 9204 4.4): a valid instruction releases, an inconsistent one is QPACK_DECODER_STREAM_ERROR. */
private fun Rows.encoderSide() {
    val fields = listOf(":authority" to "www.example.com", ":path" to "/sample/path")
    val encode = listOf(QpackOp.Capacity(4096), QpackOp.Encode(4, fields))

    fun inserts(): Array<QpackEvent> = arrayOf(QpackEvent.Encoded(4, 2, "0300"))

    encoder(
        "B.2",
        "a Section Acknowledgment for the stream with the outstanding section releases it",
        decoderStream = "84",
        plan = encode + QpackOp.DecoderStream,
        verdict = ran(*inserts(), QpackEvent.Outstanding(0, 0)),
    )
    encoder(
        "4.4.1",
        "an outstanding section is outstanding until the decoder stream says otherwise",
        decoderStream = "",
        plan = encode + QpackOp.DecoderStream,
        verdict = ran(*inserts(), QpackEvent.Outstanding(1, 1)),
    )
    encoder(
        "4.4.1",
        "a Section Acknowledgment for a stream with no outstanding section is QPACK_DECODER_STREAM_ERROR",
        decoderStream = "88",
        plan = encode + QpackOp.DecoderStream,
        verdict = refused(DECODER_STREAM, "QpackSectionAckWithoutOutstanding", *inserts()),
    )
    encoder(
        "4.4.1",
        "a second Section Acknowledgment for the same section is QPACK_DECODER_STREAM_ERROR",
        decoderStream = "8484",
        plan = encode + QpackOp.DecoderStream,
        verdict = refused(DECODER_STREAM, "QpackSectionAckWithoutOutstanding", *inserts()),
    )
    encoder(
        "4.4.1",
        "a Section Acknowledgment before anything was encoded is QPACK_DECODER_STREAM_ERROR",
        decoderStream = "84",
        plan = listOf(QpackOp.DecoderStream),
        verdict = refused(DECODER_STREAM, "QpackSectionAckWithoutOutstanding"),
    )
    encoder(
        "4.4.2",
        "a Stream Cancellation releases the stream's sections",
        decoderStream = "44",
        plan = encode + QpackOp.DecoderStream,
        verdict = ran(*inserts(), QpackEvent.Outstanding(0, 0)),
    )
    encoder(
        "4.4.2",
        "a Stream Cancellation for a stream with nothing outstanding is allowed",
        decoderStream = "48",
        plan = encode + QpackOp.DecoderStream,
        verdict = ran(*inserts(), QpackEvent.Outstanding(1, 1)),
    )
    encoder(
        "4.4.2",
        "a Section Acknowledgment after the stream was cancelled is QPACK_DECODER_STREAM_ERROR",
        decoderStream = "4484",
        plan = encode + QpackOp.DecoderStream,
        verdict = refused(DECODER_STREAM, "QpackSectionAckWithoutOutstanding", *inserts()),
    )
    encoder(
        "4.4.3",
        "an Insert Count Increment within the insertions made is allowed",
        decoderStream = "02",
        plan = encode + QpackOp.DecoderStream,
        verdict = ran(*inserts(), QpackEvent.Outstanding(1, 0)),
    )
    encoder(
        "4.4.3",
        "an Insert Count Increment of zero is QPACK_DECODER_STREAM_ERROR",
        decoderStream = "00",
        plan = encode + QpackOp.DecoderStream,
        verdict = refused(DECODER_STREAM, "QpackInsertCountIncrementPastInserts", *inserts()),
    )
    encoder(
        "4.4.3",
        "an Insert Count Increment past the insertions made is QPACK_DECODER_STREAM_ERROR",
        decoderStream = "03",
        plan = encode + QpackOp.DecoderStream,
        verdict = refused(DECODER_STREAM, "QpackInsertCountIncrementPastInserts", *inserts()),
    )
    encoder(
        "4.4.3",
        "increments that together pass the insertions made are QPACK_DECODER_STREAM_ERROR",
        decoderStream = "0102",
        plan = encode + QpackOp.DecoderStream,
        verdict = refused(DECODER_STREAM, "QpackInsertCountIncrementPastInserts", *inserts()),
    )
    encoder(
        "4.4.3",
        "an Insert Count Increment with nothing inserted is QPACK_DECODER_STREAM_ERROR",
        decoderStream = "01",
        plan = listOf(QpackOp.DecoderStream),
        verdict = refused(DECODER_STREAM, "QpackInsertCountIncrementPastInserts"),
    )
    encoder(
        "4.2",
        "the decoder stream ends in the middle of an instruction: a closed critical stream",
        decoderStream = "ff",
        plan = listOf(QpackOp.DecoderStream),
        verdict = refused(Http3ErrorCode.CLOSED_CRITICAL_STREAM, "QpackInstructionTruncated"),
    )
    encoder(
        "4.4",
        "an unterminated integer on the decoder stream is QPACK_DECODER_STREAM_ERROR",
        decoderStream = "ff" + "ff".repeat(11),
        plan = listOf(QpackOp.DecoderStream),
        verdict = refused(DECODER_STREAM, "MalformedQpackInstruction"),
    )
}

internal val qpackRows: List<QpackRow> =
    Rows()
        .apply {
            appendixB()
            staticTable()
            huffman()
            dynamicTable()
            requiredInsertCountAndBase()
            sectionErrors()
            blockedStreams()
            decoderStream()
            encoderSide()
        }.rows

/**
 * RFC 9204 rule by rule on the sans-io QPACK decoder and encoder: the specification's Appendix B examples, the static
 * table (Appendix A) and the Huffman code (RFC 7541 Appendix B) as the RFC prints them, the dynamic table (insert,
 * duplicate, set capacity, eviction), the Required Insert Count's wrap and the Base's sign, post-Base references,
 * blocked streams and their limit, the decoder stream (Section Acknowledgment, Stream Cancellation, Insert Count
 * Increment) and every error a decoder or encoder must end the connection for, each with its error code.
 *
 * A row's instruction stream (the encoder stream of a decoder row, the decoder stream of an encoder row) runs at every
 * split of its bytes: an instruction must frame and apply the same however the stream is cut. A field section reaches
 * the decoder whole, as a QUIC stream's frame layer hands it.
 */
internal class QpackConformanceTest : ConformanceTable<QpackVerdict>("qpack") {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    override val workBudget get() = WorkBudget(base = 16, perByte = 3)

    private val byId: Map<CaseId, QpackRow> =
        qpackRows.associateBy { it.id }.also {
            check(it.size == qpackRows.size) {
                "two rows share an id: ${qpackRows.groupBy { r ->
                    r.id
                }.filter { e -> e.value.size > 1 }.keys}"
            }
        }

    override val cases: List<Case<QpackVerdict>> =
        qpackRows.map { row -> Case(row.id, script { peer(hexBuffer(row.stream)) }, row.verdict) }

    override fun observe(
        case: Case<QpackVerdict>,
        steps: List<Step>,
    ): QpackVerdict {
        val row = byId.getValue(case.id)
        val pieces: List<ReadBuffer> = steps.filterIsInstance<Step.Peer>().map { it.bytes }.filter { it.remaining() > 0 }
        return when (row.role) {
            QpackRow.Role.Decoder -> QpackDecoderMachine(row.maxCapacity, row.maxBlocked).run(row.plan, pieces)
            QpackRow.Role.Encoder -> QpackEncoderMachine(row.maxCapacity, row.maxBlocked).run(row.plan, pieces)
        }
    }

    override fun splitsOf(case: Case<QpackVerdict>): List<Split> = case.script.splits()
}
