package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.outcome.Value

/**
 * The stateful QPACK **decoder** for one connection (RFC 9204): owns the decoder dynamic table, applies the peer's
 * encoder-stream instructions to it ([receive]), and decodes encoded field sections ([read]), static and dynamic
 * representations alike. A section that references entries not inserted yet is [QpackSectionRead.Blocked] until
 * [insertCount] reaches its Required Insert Count (§2.2.1); [resume] then finishes it.
 *
 * A section references only the entries below its Required Insert Count (§2.2.3); one that reaches an entry at or beyond it,
 * or one evicted, fails (QPACK_DECOMPRESSION_FAILED). A Required Insert Count above what its references need is taken: §2.2.3
 * lets a decoder refuse it and does not make it.
 *
 * Does no I/O and waits for nothing: the caller waits, and sends what [QpackAcknowledgments] says. One caller at a time,
 * but for [unblocked].
 *
 * One instance per connection; [maxCapacity] is the `SETTINGS_QPACK_MAX_TABLE_CAPACITY` *we* advertise
 * (the ceiling the peer's encoder must respect).
 */
internal class QpackDecoder(
    maxCapacity: Long,
    // The most a field section may decode to (RFC 9114 §4.2.2), checked field by field while it decodes.
    private val maxFieldSectionSize: Long = DEFAULT_MAX_FIELD_SECTION_SIZE,
    // The SETTINGS_QPACK_BLOCKED_STREAMS we advertised: the most streams that may wait on the encoder stream at once.
    private val maxBlockedStreams: Long = DEFAULT_MAX_BLOCKED_STREAMS,
    // The most field lines a section may hold, its pseudo-header fields not counted.
    private val maxFields: Int = Int.MAX_VALUE,
) {
    private val table = QpackDynamicTable(maxCapacity)
    private val blocked = QpackBlockedStreams()

    /** Whether the peer's encoder may use a dynamic table at all: a decoder of capacity zero has no references to cancel (RFC 9204 §2.2.2.2). */
    val hasDynamicTable: Boolean get() = table.maxCapacity > 0

    /** Insertions into the table so far (RFC 9204 §3.2.4). */
    public val insertCount: InsertCount get() = table.insertCount

    /** Streams waiting on the encoder stream now. */
    public val blockedStreams: Int get() = blocked.count

    /**
     * Apply one encoder-stream instruction (RFC 9204 §4.3) to the table. Throws [Http3StreamException] with
     * [Http3ErrorCode.QPACK_ENCODER_STREAM_ERROR] on one that violates the table's invariants (over-capacity, dangling
     * reference).
     */
    public fun receive(instruction: QpackEncoderInstruction) {
        when (instruction) {
            is QpackEncoderInstruction.SetCapacity ->
                if (!table.setCapacity(instruction.capacity)) {
                    throw Http3StreamException(Http3Violation.Qpack.QpackSetCapacityExceedsMax(instruction.capacity))
                }
            is QpackEncoderInstruction.InsertWithNameRef -> {
                val name =
                    if (instruction.isStatic) staticName(instruction.nameIndex) else relativeEntry(instruction.nameIndex).name
                insertOrThrow(name, instruction.value)
            }
            is QpackEncoderInstruction.InsertWithLiteralName -> insertOrThrow(instruction.name, instruction.value)
            is QpackEncoderInstruction.Duplicate -> {
                val entry = relativeEntry(instruction.index)
                table.duplicate(entry).let { }
            }
        }
    }

    /**
     * Reads the encoded field section (RFC 9204 §4.5) that [section] holds.
     *
     * Any failure to decode it (a bad prefix, an out-of-range index, a malformed integer or string, a read past the
     * section: see [isMalformedInput]) is a *connection* error of type QPACK_DECOMPRESSION_FAILED (§2.2), raised as the
     * one [Http3StreamException]. Anything else thrown is a bug here and is rethrown as it is.
     *
     * A [QpackSectionRead.Blocked] has taken one of the places we advertised for blocked streams, which [unblocked] gives
     * back; one more than those is a connection error (§2.1.2).
     */
    public fun read(
        section: ReadBuffer,
        scratchPool: BufferPool?,
        memory: BufferFactory,
    ): QpackSectionRead {
        val prefix =
            try {
                QpackFieldSectionPrefix.decode(section, table.maxEntries, table.insertCount)
            } catch (e: Throwable) {
                if (!isMalformedInput(e)) throw e // our own bug, not the peer's section
                throw Http3StreamException(Http3Violation.Qpack.QpackDecompressionFailed(e))
            }
        if (prefix.requiredInsertCount <= table.insertCount) {
            return readLines(section, prefix.requiredInsertCount, prefix.base, scratchPool, memory)
        }
        if (!blocked.tryEnter(maxBlockedStreams)) {
            throw Http3StreamException(Http3Violation.Qpack.QpackBlockedStreamsExceeded(maxBlockedStreams))
        }
        return QpackSectionRead.Blocked(prefix.requiredInsertCount, prefix.base)
    }

    /** Reads the rest of a section [read] left [waited], now that [insertCount] has reached what it required. */
    public fun resume(
        waited: QpackSectionRead.Blocked,
        section: ReadBuffer,
        scratchPool: BufferPool?,
        memory: BufferFactory,
    ): QpackSectionRead.Read {
        check(waited.requiredInsertCount <= table.insertCount) { "the section still waits for ${waited.requiredInsertCount}" }
        return readLines(section, waited.requiredInsertCount, waited.base, scratchPool, memory)
    }

    /** A [QpackSectionRead.Blocked] section's wait ended, however it did: once for each. Safe from any thread. */
    public fun unblocked() {
        blocked.leave()
    }

    private fun tooManyFields(
        into: SectionBuilder,
        requiredInsertCount: InsertCount,
    ): QpackSectionRead.Read {
        into.abandon()
        return QpackSectionRead.TooLarge(Http3Violation.Fields.TooManyFields(maxFields), requiredInsertCount)
    }

    private fun readLines(
        section: ReadBuffer,
        requiredInsertCount: InsertCount,
        base: Long,
        scratchPool: BufferPool?,
        memory: BufferFactory,
    ): QpackSectionRead.Read {
        val into = SectionBuilder(memory, section.remaining(), maxFieldSectionSize)
        return try {
            while (section.hasRemaining()) {
                readLine(section, base, requiredInsertCount.value, scratchPool, into)
                if (into.count > maxFields) return tooManyFields(into, requiredInsertCount)
            }
            QpackSectionRead.Fields(into.finish(), requiredInsertCount)
        } catch (e: FieldSectionOverrun) {
            into.abandon()
            QpackSectionRead.TooLarge(Http3Violation.Fields.FieldSectionTooLarge(maxFieldSectionSize.bytes), requiredInsertCount)
        } catch (e: Throwable) {
            into.abandon()
            if (!isMalformedInput(e)) throw e // our own bug, not the peer's section
            throw Http3StreamException(Http3Violation.Qpack.QpackDecompressionFailed(e))
        }
    }

    /** One field line of a section (RFC 9204 §4.5), into [into]: a regular field's value is never made a String. */
    private fun readLine(
        buffer: ReadBuffer,
        base: Long,
        required: Long,
        scratchPool: BufferPool?,
        into: SectionBuilder,
    ) {
        val first = buffer.readByte().toInt() and 0xFF
        // The name of a line that carries a value (a literal one), or the end of a line that is a whole entry.
        val name =
            when {
                // Indexed Field Line (§4.5.2): 1 T index:6 — T=1 static, T=0 dynamic (relative to Base).
                first and 0x80 != 0 -> {
                    val index = QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 6)
                    val entry =
                        if (first and 0x40 != 0) {
                            staticEntry(buffer, index)
                        } else {
                            dynamicRelativeToBase(buffer, base, required, index)
                        }
                    addEntry(into, entry)
                    return
                }
                // Literal with Name Reference (§4.5.4): 0 1 N T nameIndex:4 — T=1 static, T=0 dynamic.
                first and 0x40 != 0 -> {
                    val nameIndex = QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 4)
                    if (first and 0x10 != 0) {
                        staticEntry(buffer, nameIndex).name
                    } else {
                        dynamicRelativeToBase(buffer, base, required, nameIndex).name
                    }
                }
                // Literal with Literal Name (§4.5.6): 0 0 1 N H nameLen:3.
                first and 0x20 != 0 ->
                    QpackStringLiteral.readFromFirstByte(buffer, first, prefixBits = 3, "QpackFieldSection.name", scratchPool, into.left)
                // Indexed Field Line with Post-Base Index (§4.5.3): 0 0 0 1 index:4 — absolute = Base + index.
                first and 0x10 != 0 -> {
                    val index = QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 4)
                    addEntry(into, dynamicPostBase(buffer, base, required, index))
                    return
                }
                // Literal with Post-Base Name Reference (§4.5.5): 0 0 0 0 N nameIndex:3.
                else -> {
                    val nameIndex = QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 3)
                    dynamicPostBaseEntry(buffer, base, required, nameIndex).name
                }
            }
        // The value string literal (7-bit length prefix): text for a pseudo-header, the octets as they are otherwise.
        if (name.startsWith(':')) {
            into.addPseudo(
                QpackHeaderField(name, QpackStringLiteral.read(buffer, prefixBits = 7, "QpackFieldSection.value", scratchPool, into.left)),
            )
            return
        }
        val valueFirst = buffer.readByte().toInt() and 0xFF
        val length = QpackPrefixedInteger.decodeFromFirstByte(buffer, valueFirst, prefixBits = 7)
        // A literal longer than what the section may still hold is refused before a copy is made of it (RFC 9114 §4.2.2).
        if (length > into.left) throw FieldSectionOverrun()
        if (length > buffer.remaining()) {
            throw DecodeException(
                fieldPath = "QpackFieldSection.value",
                bufferPosition = buffer.position(),
                expected = "$length string byte(s) available",
                actual = "${buffer.remaining()} byte(s) remaining",
            )
        }
        if (valueFirst and 0x80 != 0) into.addHuffman(name, buffer, length.toInt()) else into.addRaw(name, buffer, length.toInt())
    }

    private fun addEntry(
        into: SectionBuilder,
        entry: QpackHeaderField,
    ) {
        if (entry.name.startsWith(':')) into.addPseudo(entry) else into.addText(entry.name, entry.value)
    }

    // --- dynamic-table resolution (field section, relative to Base) ---

    private fun dynamicRelativeToBase(
        buffer: ReadBuffer,
        base: Long,
        required: Long,
        relativeIndex: Long,
    ): QpackHeaderField = liveEntry(buffer, base - 1 - relativeIndex, required)

    private fun dynamicPostBase(
        buffer: ReadBuffer,
        base: Long,
        required: Long,
        postBaseIndex: Long,
    ): QpackHeaderField = liveEntry(buffer, base + postBaseIndex, required)

    private fun dynamicPostBaseEntry(
        buffer: ReadBuffer,
        base: Long,
        required: Long,
        postBaseIndex: Long,
    ): QpackHeaderField = liveEntry(buffer, base + postBaseIndex, required)

    // A section may reference only the entries below its Required Insert Count (RFC 9204 §2.2.3), live or not.
    private fun liveEntry(
        buffer: ReadBuffer,
        absoluteIndex: Long,
        required: Long,
    ): QpackHeaderField {
        val entry =
            (if (absoluteIndex < required) table.getByAbsolute(absoluteIndex) else null)
                ?: throw DecodeException(
                    fieldPath = "QpackFieldSection.dynamicIndex",
                    bufferPosition = buffer.position(),
                    expected = "a live dynamic-table entry below the Required Insert Count $required",
                    actual = "absolute index $absoluteIndex (evicted, never inserted, or not below it)",
                )
        return entry.field
    }

    private fun staticEntry(
        buffer: ReadBuffer,
        index: Long,
    ): QpackHeaderField {
        if (index < 0 || index >= QpackStaticTable.size) {
            throw DecodeException(
                fieldPath = "QpackFieldSection.staticIndex",
                bufferPosition = buffer.position(),
                expected = "a static-table index in 0..${QpackStaticTable.size - 1}",
                actual = index.toString(),
            )
        }
        return QpackStaticTable.entry(index.toInt())
    }

    // --- encoder-instruction helpers (relative to the most recent insert) ---

    /** Resolve an encoder-stream relative index (RFC 9204 §3.2.5): absolute = insertCount - 1 - index. */
    private fun relativeEntry(relativeIndex: Long): QpackDynamicTable.Entry =
        table.getByAbsolute(table.insertCount.value - 1 - relativeIndex)
            ?: throw Http3StreamException(Http3Violation.Qpack.QpackEncoderRelativeIndexMissing(relativeIndex))

    private fun staticName(index: Long): String {
        if (index < 0 || index >= QpackStaticTable.size) {
            throw Http3StreamException(Http3Violation.Qpack.QpackStaticNameIndexOutOfRange(index))
        }
        return QpackStaticTable.entry(index.toInt()).name
    }

    private fun insertOrThrow(
        name: String,
        value: String,
    ) {
        if (table.insert(name, value) == null) {
            throw exceedsCapacity(qpackEntrySize(name, value))
        }
    }

    private fun exceedsCapacity(size: Long) =
        Http3StreamException(Http3Violation.Qpack.QpackInsertExceedsCapacity(size.bytes, table.capacity.bytes))
}

/** What [QpackDecoder.read] made of a field section. */
internal sealed interface QpackSectionRead {
    /**
     * The insertions the section's references need; zero when it has none. A section with any is outstanding at the
     * peer's encoder until it is acknowledged or cancelled.
     */
    public val requiredInsertCount: InsertCount

    /** The section has been read to its end. */
    public sealed interface Read : QpackSectionRead

    /** The section, read: to be acknowledged if it has references (RFC 9204 §4.4.1). Its arena is the holder's to [ReceivedSection.release]. */
    @Value
    class Fields internal constructor(
        val section: ReceivedSection,
        override val requiredInsertCount: InsertCount,
    ) : Read

    /**
     * The section passed the size we take (RFC 9114 §4.2.2): refused with [violation], not malformed. The table is as the
     * encoder stream left it, so the connection goes on; cancelled if it has references (RFC 9204 §4.4.2), so the peer can
     * evict them.
     */
    @Value
    public class TooLarge internal constructor(
        public val violation: Http3Violation,
        override val requiredInsertCount: InsertCount,
    ) : Read

    /** The section's lines wait, unread, for insertions the encoder stream has yet to bring: [QpackDecoder.resume]. */
    @Value
    public class Blocked internal constructor(
        override val requiredInsertCount: InsertCount,
        internal val base: Long,
    ) : QpackSectionRead
}
