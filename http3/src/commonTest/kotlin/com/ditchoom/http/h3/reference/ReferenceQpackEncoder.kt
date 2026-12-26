package com.ditchoom.http.h3.reference

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamId
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.InsertCount
import com.ditchoom.http.h3.InsertCountDelta
import com.ditchoom.http.h3.QpackDecoderInstruction
import com.ditchoom.http.h3.QpackEncoderInstruction
import com.ditchoom.http.h3.QpackFieldSectionPrefix
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.QpackPrefixedInteger
import com.ditchoom.http.h3.QpackStaticTable
import com.ditchoom.http.h3.QpackStringLiteral
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// Frozen: what com.ditchoom.socket.http3 had at 417f5cb97, for QpackReferenceTests to hold QPACK to; but for where RFC 9204 changes
// the answer, which is here and counted in [RfcChanges]: an entry whose insertion is not acknowledged is not evicted (§2.1.1), by an
// insertion, a Duplicate or a lower capacity.

/** How often each RFC 9204 change was the difference to what 417f5cb97 did. */
internal object RfcChanges {
    var insertBecameLiteral = 0
    var duplicateNotMade = 0
    var capacityNotLowered = 0
    var referenceBeyondRequiredInsertCount = 0

    fun reset() {
        referenceBeyondRequiredInsertCount = 0
        insertBecameLiteral = 0
        duplicateNotMade = 0
        capacityNotLowered = 0
    }
}

internal class ReferenceQpackEncoder(
    peerMaxCapacity: Long,
    private val peerMaxBlockedStreams: Long = 0,
    private val emit: suspend (QpackEncoderInstruction) -> Unit,
) {
    private val table = ReferenceQpackDynamicTable(peerMaxCapacity)
    private var knownReceivedCount = InsertCount.ZERO
    private val mutex = Mutex()
    private val outstandingSections = mutableMapOf<Http3StreamId, ArrayDeque<OutstandingSection>>()
    private val entryRefCount = HashMap<Long, Int>()

    private class OutstandingSection(
        val requiredInsertCount: InsertCount,
        val referencedAbsolutes: List<Long>,
    )

    val insertCountValue: InsertCount get() = table.insertCount

    internal fun outstandingStreams(): Int = outstandingSections.size

    suspend fun setCapacity(capacity: Long) {
        mutex.withLock {
            if (capacity == 0L || capacity > table.maxCapacity) return
            if (capacity < table.capacity &&
                !table.canShrinkTo(capacity) { it.absoluteIndex < knownReceivedCount.value && !entryRefCount.containsKey(it.absoluteIndex) }
            ) {
                RfcChanges.capacityNotLowered++
                return
            }
            if (!table.setCapacity(capacity)) return
            emit(QpackEncoderInstruction.SetCapacity(capacity))
        }
    }

    suspend fun encodeSection(
        fields: List<QpackHeaderField>,
        streamId: Http3StreamId,
        pool: BufferPool,
    ): ReadBuffer =
        mutex.withLock {
            val sectionRefs = ArrayList<Long>()
            val ops = ArrayList<Op>(fields.size)
            var maxReferencedAbsolute = -1L
            val canBlock = canBlockStream(streamId)
            for (field in fields) {
                val op = planField(field, sectionRefs, canBlock)
                if (op is Op.DynamicIndexed) maxReferencedAbsolute = maxOf(maxReferencedAbsolute, op.absoluteIndex)
                ops += op
            }
            val requiredInsertCount = InsertCount(if (maxReferencedAbsolute < 0) 0L else maxReferencedAbsolute + 1)
            val base = requiredInsertCount.value

            val size = prefixUpperBound + ops.sumOf { it.maxSize(base) }
            val buffer = pool.allocate(size.bytes)
            QpackFieldSectionPrefix.encode(buffer, requiredInsertCount, base, table.maxEntries)
            for (op in ops) op.encode(buffer, base)
            buffer.resetForRead()

            if (requiredInsertCount > InsertCount.ZERO) {
                for (absolute in sectionRefs) entryRefCount[absolute] = (entryRefCount[absolute] ?: 0) + 1
                outstandingSections
                    .getOrPut(streamId) { ArrayDeque() }
                    .addLast(OutstandingSection(requiredInsertCount, sectionRefs))
            }
            buffer
        }

    private suspend fun planField(
        field: QpackHeaderField,
        sectionRefs: MutableList<Long>,
        canBlock: Boolean,
    ): Op {
        QpackStaticTable.findExact(field.name, field.value)?.let { return Op.StaticIndexed(it.toLong()) }

        val dynamicExact = table.findExact(field.name, field.value)
        if (dynamicExact != null) {
            if (canBlock && table.isDraining(dynamicExact) && !table.canInsertWithoutEviction(field.name, field.value)) {
                val refreshed = tryDuplicate(dynamicExact, sectionRefs)
                if (refreshed != null) {
                    sectionRefs += refreshed
                    return Op.DynamicIndexed(refreshed)
                }
            }
            if (dynamicExact < knownReceivedCount.value || canBlock) {
                sectionRefs += dynamicExact
                return Op.DynamicIndexed(dynamicExact)
            }
            return literalFor(field)
        }
        val inserted = tryInsertForFutureReuse(field, sectionRefs)
        if (inserted != null && canBlock) {
            sectionRefs += inserted
            return Op.DynamicIndexed(inserted)
        }
        return literalFor(field)
    }

    private fun literalFor(field: QpackHeaderField): Op {
        val staticName = QpackStaticTable.findName(field.name)
        return if (staticName != null) {
            Op.LiteralNameRef(staticName.toLong(), field.value)
        } else {
            Op.LiteralName(field.name, field.value)
        }
    }

    private fun canBlockStream(streamId: Http3StreamId): Boolean {
        if (peerMaxBlockedStreams <= 0) return false
        var blocked = 0
        var thisStreamAlreadyBlocking = false
        for ((id, sections) in outstandingSections) {
            if (sections.any { it.requiredInsertCount > knownReceivedCount }) {
                blocked++
                if (id == streamId) thisStreamAlreadyBlocking = true
            }
        }
        return thisStreamAlreadyBlocking || blocked < peerMaxBlockedStreams
    }

    private suspend fun tryInsertForFutureReuse(
        field: QpackHeaderField,
        sectionRefs: List<Long>,
    ): Long? {
        val inserted =
            table.insertIfEvictable(field.name, field.value) { entry ->
                entry.absoluteIndex < knownReceivedCount.value &&
                    !entryRefCount.containsKey(entry.absoluteIndex) &&
                    entry.absoluteIndex !in sectionRefs
            } ?: run {
                if (table.wouldInsert(field.name, field.value) {
                        !entryRefCount.containsKey(it.absoluteIndex) &&
                            it.absoluteIndex !in sectionRefs
                    }
                ) {
                    RfcChanges.insertBecameLiteral++
                }
                return null
            }
        val staticName = QpackStaticTable.findName(field.name)
        if (staticName != null) {
            emit(QpackEncoderInstruction.InsertWithNameRef(staticName.toLong(), isStatic = true, value = field.value))
        } else {
            emit(QpackEncoderInstruction.InsertWithLiteralName(field.name, field.value))
        }
        return inserted
    }

    private suspend fun tryDuplicate(
        absoluteIndex: Long,
        sectionRefs: List<Long>,
    ): Long? {
        val entry = table.getByAbsolute(absoluteIndex) ?: return null
        val relativeIndex = table.insertCount.value - 1 - absoluteIndex
        val inserted =
            table.insertIfEvictable(entry.name, entry.value) { e ->
                e.absoluteIndex < knownReceivedCount.value &&
                    !entryRefCount.containsKey(e.absoluteIndex) &&
                    e.absoluteIndex !in sectionRefs
            } ?: run {
                if (table.wouldInsert(entry.name, entry.value) {
                        !entryRefCount.containsKey(it.absoluteIndex) &&
                            it.absoluteIndex !in sectionRefs
                    }
                ) {
                    RfcChanges.duplicateNotMade++
                }
                return null
            }
        emit(QpackEncoderInstruction.Duplicate(relativeIndex))
        return inserted
    }

    suspend fun processDecoderInstruction(instruction: QpackDecoderInstruction) {
        mutex.withLock {
            when (instruction) {
                is QpackDecoderInstruction.InsertCountIncrement -> {
                    val updated = knownReceivedCount + instruction.increment
                    if (instruction.increment <= InsertCountDelta.ZERO || updated > table.insertCount) {
                        throw Http3StreamException(Http3Violation.Qpack.QpackInsertCountIncrementPastInserts(instruction.increment))
                    }
                    knownReceivedCount = updated
                }
                is QpackDecoderInstruction.SectionAck -> {
                    val sections = outstandingSections[instruction.streamId]
                    val section =
                        sections?.removeFirstOrNull()
                            ?: throw Http3StreamException(
                                Http3Violation.Qpack.QpackSectionAckWithoutOutstanding(instruction.streamId),
                            )
                    if (sections.isEmpty()) outstandingSections.remove(instruction.streamId)
                    for (absolute in section.referencedAbsolutes) releaseRef(absolute)
                    if (section.requiredInsertCount > knownReceivedCount) knownReceivedCount = section.requiredInsertCount
                }
                is QpackDecoderInstruction.StreamCancellation ->
                    outstandingSections.remove(instruction.streamId)?.forEach { section ->
                        section.referencedAbsolutes.forEach { releaseRef(it) }
                    }
            }
        }
    }

    private fun releaseRef(absolute: Long) {
        val count = entryRefCount[absolute] ?: return
        if (count <= 1) entryRefCount.remove(absolute) else entryRefCount[absolute] = count - 1
    }

    private val prefixUpperBound = 20

    private sealed interface Op {
        fun maxSize(base: Long): Int

        fun encode(
            buffer: WriteBuffer,
            base: Long,
        )

        data class StaticIndexed(
            val index: Long,
        ) : Op {
            override fun maxSize(base: Long) = QpackPrefixedInteger.encodedLength(index, prefixBits = 6)

            override fun encode(
                buffer: WriteBuffer,
                base: Long,
            ) = QpackPrefixedInteger.encode(buffer, index, prefixBits = 6, firstByteFlags = 0xC0)
        }

        data class DynamicIndexed(
            val absoluteIndex: Long,
        ) : Op {
            private fun relative(base: Long) = base - 1 - absoluteIndex

            override fun maxSize(base: Long) = QpackPrefixedInteger.encodedLength(relative(base), prefixBits = 6)

            override fun encode(
                buffer: WriteBuffer,
                base: Long,
            ) = QpackPrefixedInteger.encode(buffer, relative(base), prefixBits = 6, firstByteFlags = 0x80)
        }

        data class LiteralNameRef(
            val staticNameIndex: Long,
            val value: String,
        ) : Op {
            override fun maxSize(base: Long) =
                QpackPrefixedInteger.encodedLength(staticNameIndex, prefixBits = 4) + QpackStringLiteral.size(value, prefixBits = 7)

            override fun encode(
                buffer: WriteBuffer,
                base: Long,
            ) {
                QpackPrefixedInteger.encode(buffer, staticNameIndex, prefixBits = 4, firstByteFlags = 0x50)
                QpackStringLiteral.write(buffer, value, prefixBits = 7)
            }
        }

        data class LiteralName(
            val name: String,
            val value: String,
        ) : Op {
            override fun maxSize(base: Long) =
                QpackStringLiteral.size(name, prefixBits = 3) + QpackStringLiteral.size(value, prefixBits = 7)

            override fun encode(
                buffer: WriteBuffer,
                base: Long,
            ) {
                QpackStringLiteral.write(buffer, name, prefixBits = 3, flags = 0x20)
                QpackStringLiteral.write(buffer, value, prefixBits = 7)
            }
        }
    }
}
