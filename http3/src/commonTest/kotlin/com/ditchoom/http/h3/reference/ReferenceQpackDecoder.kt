package com.ditchoom.http.h3.reference

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.h3.DEFAULT_MAX_BLOCKED_STREAMS
import com.ditchoom.http.h3.DEFAULT_MAX_FIELD_SECTION_SIZE
import com.ditchoom.http.h3.FieldSectionOverrun
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamId
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.InsertCount
import com.ditchoom.http.h3.QpackEncoderInstruction
import com.ditchoom.http.h3.QpackFieldSectionPrefix
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.QpackPrefix
import com.ditchoom.http.h3.QpackPrefixedInteger
import com.ditchoom.http.h3.QpackStaticTable
import com.ditchoom.http.h3.QpackStringLiteral
import com.ditchoom.http.h3.qpackEntrySize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// Frozen: what com.ditchoom.socket.http3 had at 417f5cb97, for QpackReferenceTests to hold QPACK to.

internal class ReferenceQpackDecoder(
    maxCapacity: Long,
    private val decoderStream: ReferenceQpackDecoderStream,
    private val maxFieldSectionSize: Long,
    private val maxBlockedStreams: Long,
    private val connectionEnded: suspend () -> Throwable,
) {
    constructor(maxCapacity: Long, decoderStream: ReferenceQpackDecoderStream) :
        this(maxCapacity, decoderStream, DEFAULT_MAX_FIELD_SECTION_SIZE, DEFAULT_MAX_BLOCKED_STREAMS, { awaitCancellation() })

    private val blockedStreams = ReferenceQpackBlockedStreams()

    internal val blockedStreamCount: Int get() = blockedStreams.count

    private val table = ReferenceQpackDynamicTable(maxCapacity)
    private val insertCount = MutableStateFlow(InsertCount.ZERO)
    private val mutex = Mutex()

    val insertCountValue: InsertCount get() = table.insertCount

    suspend fun applyEncoderInstruction(instruction: QpackEncoderInstruction) {
        val totalInserts =
            mutex.withLock {
                when (instruction) {
                    is QpackEncoderInstruction.SetCapacity ->
                        if (!table.setCapacity(instruction.capacity)) {
                            throw Http3StreamException(Http3Violation.Qpack.QpackSetCapacityExceedsMax(instruction.capacity))
                        }
                    is QpackEncoderInstruction.InsertWithNameRef -> {
                        val name =
                            if (instruction.isStatic) {
                                staticName(
                                    instruction.nameIndex,
                                )
                            } else {
                                relativeEntry(instruction.nameIndex).name
                            }
                        insertOrThrow(name, instruction.value)
                    }
                    is QpackEncoderInstruction.InsertWithLiteralName -> insertOrThrow(instruction.name, instruction.value)
                    is QpackEncoderInstruction.Duplicate -> {
                        val entry = relativeEntry(instruction.index)
                        insertOrThrow(entry.name, entry.value)
                    }
                }
                insertCount.value = table.insertCount
                table.insertCount
            }
        decoderStream.reportInsertsUpTo(totalInserts)
    }

    suspend fun decodeSection(
        buffer: ReadBuffer,
        streamId: Http3StreamId,
        scratchPool: BufferPool?,
    ): List<QpackHeaderField> = decodeSection(buffer, streamId, scratchPool, ReferenceBlockedSection.Unwatched)

    internal suspend fun decodeSection(
        buffer: ReadBuffer,
        streamId: Http3StreamId,
        scratchPool: BufferPool?,
        stream: ReferenceBlockedSection,
    ): List<QpackHeaderField> {
        val prefix: QpackPrefix =
            try {
                QpackFieldSectionPrefix.decode(buffer, table.maxEntries, insertCount.value)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                throw Http3StreamException(Http3Violation.Qpack.QpackDecompressionFailed(e))
            }
        val referencesTable = prefix.requiredInsertCount > InsertCount.ZERO
        var section = buffer
        if (prefix.requiredInsertCount > insertCount.value) {
            section = stream.detach(buffer)
            awaitInserts(prefix.requiredInsertCount, streamId, stream)
        }
        val fields: List<QpackHeaderField>
        try {
            fields =
                mutex.withLock {
                    buildList {
                        var left = maxFieldSectionSize
                        while (section.hasRemaining()) {
                            val field = decodeFieldLine(section, prefix.base, prefix.requiredInsertCount.value, scratchPool, left)
                            left -= qpackEntrySize(field.name, field.value)
                            if (left < 0) throw FieldSectionOverrun()
                            add(field)
                        }
                    }
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: FieldSectionOverrun) {
            if (referencesTable) decoderStream.cancelStream(streamId)
            throw Http3StreamException(Http3Violation.Fields.FieldSectionTooLarge(maxFieldSectionSize.bytes))
        } catch (e: Throwable) {
            throw Http3StreamException(Http3Violation.Qpack.QpackDecompressionFailed(e))
        } finally {
            if (section !== buffer) section.freeIfNeeded()
        }
        if (prefix.requiredInsertCount > InsertCount.ZERO) {
            decoderStream.acknowledgeSection(streamId, prefix.requiredInsertCount)
        }
        return fields
    }

    private suspend fun awaitInserts(
        required: InsertCount,
        streamId: Http3StreamId,
        stream: ReferenceBlockedSection,
    ) {
        if (!blockedStreams.tryEnter(maxBlockedStreams)) {
            throw Http3StreamException(Http3Violation.Qpack.QpackBlockedStreamsExceeded(maxBlockedStreams))
        }
        val abandoned: Throwable? =
            try {
                coroutineScope {
                    val inserted = async { insertCount.first { it >= required } }
                    val streamGone = async { stream.awaitAbandoned() }
                    val connectionGone = async { connectionEnded() }
                    val reason: Throwable? =
                        select {
                            inserted.onAwait { null }
                            streamGone.onAwait { it }
                            connectionGone.onAwait { it }
                        }
                    coroutineContext.cancelChildren()
                    reason
                }
            } finally {
                blockedStreams.leave()
            }
        if (abandoned != null) {
            try {
                decoderStream.cancelStream(streamId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
            throw abandoned
        }
    }

    suspend fun cancelStream(streamId: Http3StreamId) = decoderStream.cancelStream(streamId)

    private fun decodeFieldLine(
        buffer: ReadBuffer,
        base: Long,
        required: Long,
        scratchPool: BufferPool?,
        left: Long,
    ): QpackHeaderField {
        val first = buffer.readByte().toInt() and 0xFF
        return when {
            first and 0x80 != 0 -> {
                val index = QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 6)
                if (first and 0x40 != 0) staticEntry(buffer, index) else dynamicRelativeToBase(buffer, base, required, index)
            }
            first and 0x40 != 0 -> {
                val nameIndex = QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 4)
                val name =
                    if (first and 0x10 != 0) {
                        staticEntry(buffer, nameIndex).name
                    } else {
                        dynamicRelativeToBase(buffer, base, required, nameIndex).name
                    }
                QpackHeaderField(name, QpackStringLiteral.read(buffer, prefixBits = 7, "QpackFieldSection.value", scratchPool, left))
            }
            first and 0x20 != 0 -> {
                val name = QpackStringLiteral.readFromFirstByte(buffer, first, prefixBits = 3, "QpackFieldSection.name", scratchPool, left)
                QpackHeaderField(name, QpackStringLiteral.read(buffer, prefixBits = 7, "QpackFieldSection.value", scratchPool, left))
            }
            first and 0x10 != 0 -> {
                val index = QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 4)
                dynamicPostBase(buffer, base, required, index)
            }
            else -> {
                val nameIndex = QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 3)
                val name = dynamicPostBaseEntry(buffer, base, required, nameIndex).name
                QpackHeaderField(name, QpackStringLiteral.read(buffer, prefixBits = 7, "QpackFieldSection.value", scratchPool, left))
            }
        }
    }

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

    // Changed from 417f5cb97 where RFC 9204 §2.2.3 changes the answer: a reference at or beyond the Required Insert Count fails, live or not.
    private fun liveEntry(
        buffer: ReadBuffer,
        absoluteIndex: Long,
        required: Long,
    ): QpackHeaderField {
        if (absoluteIndex >= required && table.getByAbsolute(absoluteIndex) != null) RfcChanges.referenceBeyondRequiredInsertCount++
        val entry =
            (if (absoluteIndex < required) table.getByAbsolute(absoluteIndex) else null)
                ?: throw DecodeException(
                    fieldPath = "QpackFieldSection.dynamicIndex",
                    bufferPosition = buffer.position(),
                    expected = "a live dynamic-table entry below the Required Insert Count $required",
                    actual = "absolute index $absoluteIndex (evicted, never inserted, or not below it)",
                )
        return QpackHeaderField(entry.name, entry.value)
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

    private fun relativeEntry(relativeIndex: Long): ReferenceQpackDynamicTable.Entry =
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
            throw Http3StreamException(
                Http3Violation.Qpack.QpackInsertExceedsCapacity((qpackEntrySize(name, value)).bytes, table.capacity.bytes),
            )
        }
    }
}
