package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer

/** How decoding one encoded file of the QPACK offline-interop corpus (github.com/qpackers/qifs) ended. */
internal sealed interface QifVerdict {
    /** Every header list of the file decoded to the .qif's [lists], in the .qif's lists' order up to the order blocks arrive in. */
    data class Decoded(
        val lists: Int,
    ) : QifVerdict

    /** The file decoded to [observed] header lists where the .qif has [expected]. */
    data class ListCountDiffers(
        val expected: Int,
        val observed: Int,
    ) : QifVerdict

    /** The decoded and the expected header lists, both sorted, first differ at [index]. */
    data class ListsDiffer(
        val index: Int,
        val expected: String,
        val observed: String,
    ) : QifVerdict

    /** The decoder ended the connection with [code] for [rule]. */
    data class Refused(
        val code: Long,
        val rule: String,
    ) : QifVerdict {
        override fun toString() = "Refused(${codeName(code)}, $rule)"
    }

    /** [sections] field sections waited for insertions the file never made. */
    data class Stuck(
        val sections: Int,
    ) : QifVerdict
}

/** The header lists of a .qif's text: a blank line ends a list; a field is `name<TAB>value`; `#` lines are comments. */
internal fun parseQif(text: String): List<List<String>> {
    val lists = ArrayList<List<String>>()
    var current = ArrayList<String>()
    for (line in text.split('\n')) {
        when {
            line.startsWith("#") -> Unit
            line.isEmpty() -> {
                if (current.isNotEmpty()) lists += current
                current = ArrayList()
            }
            else -> current += line.replace("\t", ": ")
        }
    }
    if (current.isNotEmpty()) lists += current
    return lists
}

/** The RFC 9204 Appendix B examples as the corpus encodes them (stream 4, 8 and 12). */
internal val appendixBLists: List<List<String>> =
    listOf(
        lines(":path" to "/index.html"),
        lines(":authority" to "www.example.com", ":path" to "/sample/path"),
        lines(":authority" to "www.example.com", ":path" to "/", "custom-key" to "custom-value"),
    )

/**
 * The table size, blocked-stream limit and ack mode a corpus file's name carries: `stem.out.TABLE.BLOCKED.ACK`.
 *
 * The corpus was written for QPACK drafts whose dynamic table had the capacity of the table size the endpoints were
 * configured with (SETTINGS) from the first octet; RFC 9204 starts it at zero until a Set Dynamic Table Capacity
 * instruction (section 3.2.3), and most of the corpus's encoders send none. [capacityFirst] is that configured size: the
 * harness plays the instruction the draft's decoder had implicitly, ahead of the file's encoder stream, which is the one
 * thing the files rely on that RFC 9204 changed. A file with no table size in its name (the examples, which send their own
 * instruction, and the malformed inputs) gets none.
 */
internal class QifConfig(
    val tableSize: Long,
    val blockedStreams: Long,
    val capacityFirst: Boolean,
) {
    companion object {
        fun of(file: String): QifConfig {
            val parts = file.split('.')
            val numbers = parts.takeLast(3).mapNotNull { it.toLongOrNull() }
            return if (parts.size >= 5 && numbers.size == 3) QifConfig(numbers[0], numbers[1], true) else QifConfig(4096, 100, false)
        }
    }
}

/**
 * Decodes one encoded file of the corpus as a decoder of [config] would: its records, in file order, each a 64-bit stream
 * id, a 32-bit length and that many octets, stream 0 being the encoder stream and any other the field section of that
 * request stream. A section that needs insertions yet to come waits for them. [expected] is the header lists the file
 * encodes; null for a file that is malformed on purpose (the verdict is then how it ended).
 */
internal fun decodeQifFile(
    bytes: ByteArray,
    config: QifConfig,
    expected: List<List<String>>?,
): QifVerdict {
    val machine = QpackDecoderMachine(config.tableSize, config.blockedStreams)
    try {
        if (config.capacityFirst && config.tableSize > 0) machine.encoderStream(hexBuffer(qint(5, 0x20, config.tableSize)))
        var at = 0
        while (at < bytes.size) {
            val stream = be(bytes, at, 8)
            val length = be(bytes, at + 8, 4).toInt()
            at += 12
            val record: ReadBuffer = bufferOf(bytes.copyOfRange(at, at + length))
            at += length
            if (stream == 0L) machine.encoderStream(record) else machine.section(stream, record)
        }
        machine.encoderStreamEnds()
    } catch (e: Http3StreamException) {
        return QifVerdict.Refused(e.errorCode, e.violation::class.simpleName ?: "violation")
    }
    if (machine.parkedSections > 0) return QifVerdict.Stuck(machine.parkedSections)
    val observed =
        machine.events.mapNotNull {
            when (it) {
                is QpackEvent.Fields -> it.fields
                is QpackEvent.Resumed -> it.fields
                else -> null
            }
        }
    // A malformed input has no header lists to match: what it decoded to is the verdict.
    if (expected == null) return QifVerdict.Decoded(observed.size)
    return compareLists(expected, observed)
}

private fun be(
    bytes: ByteArray,
    at: Int,
    size: Int,
): Long {
    var v = 0L
    for (i in 0 until size) v = (v shl 8) or (bytes[at + i].toLong() and 0xFF)
    return v
}

/** Blocks may arrive in another order than the .qif lists them: both sides are sorted (the corpus's sort-qif.pl does the same). */
internal fun compareLists(
    expected: List<List<String>>,
    observed: List<List<String>>,
): QifVerdict {
    if (expected.size != observed.size) return QifVerdict.ListCountDiffers(expected.size, observed.size)
    val want = expected.map { it.joinToString("\n") }.sorted()
    val got = observed.map { it.joinToString("\n") }.sorted()
    for (i in want.indices) if (want[i] != got[i]) return QifVerdict.ListsDiffer(i, want[i], got[i])
    return QifVerdict.Decoded(expected.size)
}
