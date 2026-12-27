package com.ditchoom.http.h3

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi

/**
 * The stateful QPACK **encoder** for one connection (RFC 9204): compresses outbound field sections
 * using the static table plus a dynamic table it grows with the instructions it asks to be sent on our QPACK
 * encoder stream ([sendInstructions]). Tracks the decoder's acknowledgments ([receive]) as a Known
 * Received Count so it knows which entries the peer has confirmed.
 *
 * Does no I/O and waits for nothing; one caller at a time. An instruction leaves before any instruction made after it,
 * and before the section it was made with: the caller sends them all between [encodeSection] and sending its section.
 *
 * **Strategy:** a field that hits the static or an *acknowledged* dynamic entry is encoded as an
 * indexed line and never blocks. An unseen field is inserted into the dynamic table; whether *this*
 * occurrence is then encoded as an index or a literal depends on the blocked-stream budget:
 *  - **Non-blocking (default / no budget):** the current occurrence is encoded as a literal and a
 *    *later* section references the entry once the peer acknowledges the insert. Never blocks.
 *  - **Blocking (within [peerMaxBlockedStreams]):** the current occurrence references the just-inserted
 *    (or an existing unacknowledged) entry directly — the section's Required Insert Count then exceeds
 *    the Known Received Count, so the peer's decoder may briefly block until our encoder-stream insert
 *    arrives (RFC 9204 §2.1.2). This compresses even first occurrences. The encoder caps the number of
 *    streams it lets become blocked at the peer's advertised `SETTINGS_QPACK_BLOCKED_STREAMS`
 *    ([peerMaxBlockedStreams]); once that many streams are blocked it falls back to the literal path.
 *
 * **Draining (RFC 9204 §2.1.3).** When a matched entry is in the table's draining region (the oldest,
 * about-to-be-evicted entries) and the table is under pressure, the encoder — if it may block — refreshes
 * it with a `Duplicate` (a cheap encoder-stream index, no value resend) and references the fresh copy, so
 * the old copy stays evictable instead of being pinned by the reference.
 *
 * **Eviction (RFC 9204 §2.1.1).** Inserting into a full table evicts its oldest entries, and an entry is
 * evictable only once its insertion is acknowledged (it is below the Known Received Count) and no
 * unacknowledged section references it: the peer's decoder, which evicts in lockstep, could not otherwise
 * resolve a reference, or would be sent a reference to an entry it has yet to be told of. When an insertion
 * (a Duplicate included) or a lower capacity would evict an entry that is not evictable, none is made: the
 * field goes as a literal (or by a reference the table has), and a later one inserts once the peer has
 * acknowledged. Nothing stays stuck: acknowledgments come with the Insert Count Increments and Section
 * Acknowledgments the decoder sends, and a peer that sends none is one whose table we may not evict from.
 * [entryRefCount] counts, per absolute index, the emitted-but-unacked sections that reference it (plus the
 * section being built); a Section Acknowledgment releases its section's references and a Stream
 * Cancellation the stream's. A peer that acknowledges and cancels nothing would have this side remember every section it was sent:
 * past [MAX_OUTSTANDING_SECTIONS] a section references nothing dynamic and is not remembered, until the peer lets some go. Nor does a
 * section for a stream the peer has cancelled: it cancels a stream once, so nothing would let go of what comes after.
 * Draining (§2.1.1.1) is a preference, not a rule: it keeps room in the table, and
 * nothing here depends on it.
 *
 * [peerMaxCapacity] is the peer's `SETTINGS_QPACK_MAX_TABLE_CAPACITY`; [peerMaxBlockedStreams] is its
 * `SETTINGS_QPACK_BLOCKED_STREAMS` (0 ⇒ the encoder stays strictly non-blocking).
 */
@ExperimentalHttpApi
@InternalHttpApi
public class QpackEncoder(
    peerMaxCapacity: ByteCount,
    private val peerMaxBlockedStreams: Long,
) {
    private val table = QpackDynamicTable(peerMaxCapacity.inWholeBytes)
    private var knownReceivedCount = InsertCount.ZERO

    // Instructions the table already reflects and the peer has not been sent, oldest first: at most one section's.
    private val unsent = ArrayDeque<QpackEncoderInstruction>()

    // Per-stream FIFO of sections we've emitted but not yet seen acked: each carries its Required
    // Insert Count (to advance the Known Received Count on ack) and the absolute indices it references
    // (to release their entry reference counts on ack/cancel). Sections that reference no dynamic
    // entry (RIC 0) are never recorded — the decoder never acks them.
    private val outstandingSections = mutableMapOf<Http3StreamId, StreamSections>()

    // The sections in it, over all streams.
    private var outstandingCount = 0

    // The streams the peer cancelled that a section may still be encoded for.
    private val cancelled = CancelledStreams()

    // The streams with a section above the Known Received Count, which the peer's decoder may have to wait on (§2.1.2), counted
    // as the sections come and go and as the count rises, so that asking costs nothing by how many streams are outstanding.
    // A stream counts once, under the highest Required Insert Count of its sections ([StreamSections.blockingRequired]); the
    // ring holds, at that count modulo its size, how many counted streams sit there. Only counts above the Known Received Count
    // are held, all up to the insert count, so the ring grows to hold the distance between the two.
    private val spare = ArrayDeque<StreamSections>()
    private var blockedStreamCount = 0
    private var blockedAt = IntArray(INITIAL_BLOCKED_RING)

    // Absolute index → number of outstanding sections referencing it. An entry present here (count ≥ 1)
    // is "pinned": an insert must not evict it (RFC 9204 §2.1.3). Absent ⇒ count 0 ⇒ evictable.
    private val entryRefCount = HashMap<Long, Int>()

    internal class OutstandingSection(
        val requiredInsertCount: InsertCount,
        val referencedAbsolutes: List<Long>,
    )

    private class StreamSections {
        val sections = ArrayDeque<OutstandingSection>()

        // The highest Required Insert Count of the sections, while it is above the Known Received Count; below it, anything.
        var blockingRequired = 0L
    }

    /** Current dynamic-table insert count — for tests/diagnostics. */
    public val insertCount: InsertCount get() = table.insertCount

    /** How many streams have a section the peer has not acknowledged. */
    public val outstandingStreams: Int get() = outstandingSections.size

    /** Whether [MAX_OUTSTANDING_SECTIONS] wait for the peer, so that the next section references the static table alone. */
    internal val remembersNoMore: Boolean get() = outstandingCount >= MAX_OUTSTANDING_SECTIONS

    /** How many streams the peer cancelled are noted, for a section still to come. */
    internal val cancelledStreams: Int get() = cancelled.count

    /** How many streams have a section the peer's decoder may have to wait on (§2.1.2): its Required Insert Count is above the Known Received Count. */
    internal val blockedStreams: Int get() = blockedStreamCount

    /**
     * Gives [send] each unsent instruction, oldest first, each done with only once [send] returns: one whose [send] threw
     * is the next call's first, so the table never holds an entry the peer is not told of.
     */
    public inline fun sendInstructions(send: (QpackEncoderInstruction) -> Unit) {
        while (hasUnsent()) {
            send(firstUnsent())
            firstSent()
        }
    }

    @PublishedApi
    internal fun hasUnsent(): Boolean = unsent.isNotEmpty()

    @PublishedApi
    internal fun firstUnsent(): QpackEncoderInstruction = unsent.first()

    @PublishedApi
    internal fun firstSent() {
        unsent.removeFirst()
    }

    /**
     * Raise the dynamic table capacity to [capacity] (≤ [peerMaxCapacity]) and tell the peer's decoder
     * via a Set Dynamic Table Capacity instruction (RFC 9204 §4.3.1). Call once after the peer's
     * SETTINGS are known; a capacity of 0 leaves the encoder static-only. A capacity that would evict an entry that is not
     * evictable (RFC 9204 §2.1.1, §4.3.1) is not set: the table keeps the capacity it has.
     */
    public fun setCapacity(capacity: ByteCount) {
        if (capacity == ByteCount.ZERO || capacity.inWholeBytes > table.maxCapacity) return
        if (capacity.inWholeBytes < table.capacity &&
            !table.canShrinkTo(capacity.inWholeBytes) { isEvictable(it.absoluteIndex, emptyList()) }
        ) {
            return
        }
        if (!table.setCapacity(capacity.inWholeBytes)) return
        unsent.addLast(QpackEncoderInstruction.SetCapacity(capacity.inWholeBytes))
    }

    /**
     * Encode [fields] for [streamId] into a freshly pool-allocated payload of a HEADERS frame. Field order is preserved
     * (HTTP semantics). Every instruction made before has been sent; those this makes are to be, before the section is.
     */
    public fun encodeSection(
        fields: List<QpackHeaderField>,
        streamId: Http3StreamId,
        pool: BufferPool,
    ): QpackEncodedSection {
        check(unsent.isEmpty()) { "${unsent.size} instructions of an earlier section are unsent" }
        // Absolute indices this section references. Held locally (not yet committed to entryRefCount)
        // so a throw mid-build leaks no pins; planField also consults it so an insert later in this
        // same section never evicts an entry an earlier line already referenced.
        val sectionRefs = ArrayList<Long>()
        val ops = ArrayList<Op>(fields.size)
        var maxReferencedAbsolute = -1L
        // One blocking decision per section: referencing unacknowledged entries makes the whole
        // section block on the peer's decoder, but every such reference still costs only this one
        // stream against the peer's blocked-stream budget.
        val canBlock = canBlockStream(streamId)
        val mayReference = !remembersNoMore && streamId !in cancelled
        for (field in fields) {
            val op = if (mayReference) planField(field, sectionRefs, canBlock) else staticFor(field)
            if (op is Op.DynamicIndexed) maxReferencedAbsolute = maxOf(maxReferencedAbsolute, op.absoluteIndex)
            ops += op
        }
        val requiredInsertCount = InsertCount(if (maxReferencedAbsolute < 0) 0L else maxReferencedAbsolute + 1)
        val base = requiredInsertCount.value // all dynamic references are pre-Base (relative)

        val size = prefixUpperBound + ops.sumOf { it.maxSize(base) }
        val buffer = pool.allocate(size.bytes)
        QpackFieldSectionPrefix.encode(buffer, requiredInsertCount, base, table.maxEntries)
        for (op in ops) op.encode(buffer, base)
        buffer.resetForRead()

        val outstanding = OutstandingSection(requiredInsertCount, sectionRefs)
        if (requiredInsertCount > InsertCount.ZERO) {
            // Commit the pins now that the section is fully built.
            for (absolute in sectionRefs) entryRefCount[absolute] = (entryRefCount[absolute] ?: 0) + 1
            addOutstanding(streamId, outstanding)
        }
        return QpackEncodedSection(buffer, streamId, outstanding)
    }

    /**
     * [section] will not be sent, so the peer will never acknowledge it: releases what it references, and frees its payload. What
     * it inserted stays, and stays to be sent.
     */
    public fun abandon(section: QpackEncodedSection) {
        letGo(section)
        section.payload.freeIfNeeded()
    }

    /** [abandon], the payload aside. Nothing happens when a Stream Cancellation let the section go already. */
    internal fun letGo(section: QpackEncodedSection) {
        val outstanding = section.outstanding
        val stream = outstandingSections[section.streamId] ?: return
        if (!stream.sections.remove(outstanding)) return
        outstandingCount--
        sectionLeft(stream, outstanding)
        if (stream.sections.isEmpty()) streamDone(section.streamId, stream)
        for (absolute in outstanding.referencedAbsolutes) releaseRef(absolute)
    }

    /**
     * Plan one field, performing the dynamic-table insertion (and its encoder-stream instruction) as a side
     * effect when the field is new and there is room. When [canBlock] is true this may reference a
     * just-inserted or otherwise-unacknowledged entry (a blocking reference); otherwise it returns a
     * literal for unacknowledged entries so the section never blocks.
     */
    private fun planField(
        field: QpackHeaderField,
        sectionRefs: MutableList<Long>,
        canBlock: Boolean,
    ): Op {
        QpackStaticTable.findExact(field.name, field.value)?.let { return Op.StaticIndexed(it.toLong()) }

        val dynamicExact = table.findExact(field.name, field.value)
        if (dynamicExact != null) {
            // The match is in the draining region (about to be evicted) and the table is under pressure:
            // refresh it via a cheap Duplicate (encoder-stream index, no value resend) and reference the
            // fresh copy, so the old one stays evictable instead of being pinned (RFC 9204 §2.1.3). Only
            // worthwhile with blocked-stream budget, since the fresh copy is unacknowledged.
            if (canBlock && !table.canDuplicateWithoutEviction(dynamicExact) && table.isDraining(dynamicExact)) {
                val refreshed = tryDuplicate(dynamicExact, sectionRefs)
                if (refreshed != null) {
                    sectionRefs += refreshed
                    return Op.DynamicIndexed(refreshed)
                }
            }
            // Reference it when it's acknowledged (never blocks) or when blocked-stream budget lets us
            // risk a reference the peer may not have processed yet (RFC 9204 §2.1.2). A pin keeps a later
            // insert in this same section from evicting it.
            // `.value` because this compares an absolute *index* against a *count*: entry i is
            // acknowledged exactly when i < KRC. The two are different quantities that happen to
            // share a number line, which is why the conversion is explicit rather than implied.
            if (dynamicExact < knownReceivedCount.value || canBlock) {
                sectionRefs += dynamicExact
                return Op.DynamicIndexed(dynamicExact)
            }
            // Present but unacknowledged and out of budget: literal this time (a later section references
            // it once acked). It already exists, so don't insert a duplicate.
            return literalFor(field)
        }

        // Not in either table: insert for future reuse. With budget, reference the fresh insert now (the
        // section blocks until our encoder-stream insert reaches the peer); otherwise literal this time.
        val inserted = tryInsertForFutureReuse(field, sectionRefs)
        if (inserted != null && canBlock) {
            sectionRefs += inserted
            return Op.DynamicIndexed(inserted)
        }
        return literalFor(field)
    }

    /** [field] with no reference to the dynamic table and no change of it. */
    private fun staticFor(field: QpackHeaderField): Op =
        QpackStaticTable.findExact(field.name, field.value)?.let { Op.StaticIndexed(it.toLong()) } ?: literalFor(field)

    /** The literal representation of [field] — name-reference when the static table has the name, else fully literal. */
    private fun literalFor(field: QpackHeaderField): Op {
        val staticName = QpackStaticTable.findName(field.name)
        return if (staticName != null) {
            Op.LiteralNameRef(staticName.toLong(), field.value)
        } else {
            Op.LiteralName(field.name, field.value)
        }
    }

    /**
     * Whether a section on [streamId] may include blocking references. True only when the peer permits
     * blocked streams ([peerMaxBlockedStreams] > 0) and either this stream is already counted as blocked
     * (so another blocking reference adds no new blocked stream) or we are still under the peer's budget.
     * A stream counts as blocked while it has an outstanding section whose Required Insert Count exceeds
     * the Known Received Count — i.e. one the peer's decoder might not yet be able to resolve.
     */
    private fun canBlockStream(streamId: Http3StreamId): Boolean {
        if (peerMaxBlockedStreams <= 0) return false
        if (blockedStreamCount < peerMaxBlockedStreams) return true
        val stream = outstandingSections[streamId] ?: return false
        return stream.blockingRequired > knownReceivedCount.value
    }

    private fun addOutstanding(
        streamId: Http3StreamId,
        section: OutstandingSection,
    ) {
        val stream = outstandingSections.getOrPut(streamId) { spare.removeLastOrNull() ?: StreamSections() }
        stream.sections.addLast(section)
        outstandingCount++
        val required = section.requiredInsertCount.value
        if (required <= knownReceivedCount.value) return
        if (stream.blockingRequired > knownReceivedCount.value) {
            if (required <= stream.blockingRequired) return
            blockedAt[slot(stream.blockingRequired)]--
        } else {
            blockedStreamCount++
        }
        stream.blockingRequired = required
        growBlockedRingFor(required)
        blockedAt[slot(required)]++
    }

    // A stream's last section is acknowledged as often as a stream is first used: its state is kept for the next, not made again.
    private fun streamDone(
        streamId: Http3StreamId,
        stream: StreamSections,
    ) {
        outstandingSections.remove(streamId)
        recycle(stream)
    }

    private fun recycle(stream: StreamSections) {
        stream.sections.clear()
        stream.blockingRequired = 0
        if (spare.size < MAX_SPARE_STREAMS) spare.addLast(stream)
    }

    /** [section] has left [stream]'s sections (acknowledged, cancelled with the rest, or abandoned): the stream may have stopped blocking, or block on less. */
    private fun sectionLeft(
        stream: StreamSections,
        section: OutstandingSection,
    ) {
        val was = stream.blockingRequired
        if (was <= knownReceivedCount.value || section.requiredInsertCount.value != was) return
        blockedAt[slot(was)]--
        var highest = 0L
        for (remaining in stream.sections) highest = maxOf(highest, remaining.requiredInsertCount.value)
        stream.blockingRequired = highest
        if (highest > knownReceivedCount.value) blockedAt[slot(highest)]++ else blockedStreamCount--
    }

    /** The Known Received Count rises to [count]: the streams that blocked on a count up to it no longer do. */
    private fun knownReceived(count: InsertCount) {
        val from = knownReceivedCount.value
        // Counts held are above the old Known Received Count and no more than a ring's length from it.
        val to = minOf(count.value, from + blockedAt.size)
        for (passed in from + 1..to) {
            val at = slot(passed)
            blockedStreamCount -= blockedAt[at]
            blockedAt[at] = 0
        }
        knownReceivedCount = count
    }

    private fun slot(required: Long): Int = (required and (blockedAt.size - 1).toLong()).toInt()

    private fun growBlockedRingFor(required: Long) {
        val distance = required - knownReceivedCount.value
        if (distance < blockedAt.size) return
        var size = blockedAt.size
        while (size <= distance) size *= 2
        val grown = IntArray(size)
        for (held in knownReceivedCount.value + 1..knownReceivedCount.value + blockedAt.size) {
            grown[(held and (size - 1).toLong()).toInt()] = blockedAt[slot(held)]
        }
        blockedAt = grown
    }

    /**
     * Whether the entry at [absoluteIndex] may be evicted (RFC 9204 §2.1.1): its insertion is acknowledged (below the Known
     * Received Count) and neither the sections out nor the one being built reference it. The reference sets, asked when
     * empty (the usual), box nothing.
     */
    private fun isEvictable(
        absoluteIndex: Long,
        sectionRefs: List<Long>,
    ): Boolean =
        absoluteIndex < knownReceivedCount.value &&
            (entryRefCount.isEmpty() || !entryRefCount.containsKey(absoluteIndex)) &&
            (sectionRefs.isEmpty() || absoluteIndex !in sectionRefs)

    /**
     * Try to add [field] to the dynamic table for future reuse, evicting oldest entries if needed but
     * never one that an outstanding section — or the section currently being built ([sectionRefs]) —
     * still references. Asks for the encoder-stream insert only when the table actually accepted it. Returns the new entry's absolute
     * index, or null if it didn't fit / fitting would evict a still-referenced entry.
     */
    private fun tryInsertForFutureReuse(
        field: QpackHeaderField,
        sectionRefs: List<Long>,
    ): Long? {
        val inserted =
            table.insertIfEvictable(field) { entry ->
                isEvictable(entry.absoluteIndex, sectionRefs)
            } ?: return null
        val staticName = QpackStaticTable.findName(field.name)
        if (staticName != null) {
            unsent.addLast(QpackEncoderInstruction.InsertWithNameRef(staticName.toLong(), isStatic = true, value = field.value))
        } else {
            unsent.addLast(QpackEncoderInstruction.InsertWithLiteralName(field.name, field.value))
        }
        return inserted
    }

    /**
     * Refresh a still-useful but **draining** entry (RFC 9204 §2.1.3): insert a fresh copy of the entry
     * at [absoluteIndex] via a Duplicate instruction — which references the source by its encoder-stream
     * relative index, so the value is not resent — then the old copy can drain out. Evicts oldest entries
     * as needed but never one that an outstanding section ([entryRefCount]) or the section being built
     * ([sectionRefs]) still references. Returns the fresh copy's absolute index, or null if the duplicate
     * can't be inserted safely.
     *
     * The relative index is captured BEFORE the insert (which advances `insertCount`); on the decoder side
     * the Duplicate is read against the same pre-insert state and the source entry is read before its own
     * duplicate-insert evicts it, so encoder and decoder stay in lockstep.
     */
    private fun tryDuplicate(
        absoluteIndex: Long,
        sectionRefs: List<Long>,
    ): Long? {
        val entry = table.getByAbsolute(absoluteIndex) ?: return null
        val relativeIndex = table.insertCount.value - 1 - absoluteIndex
        val inserted =
            table.insertIfEvictable(entry.field) { e ->
                isEvictable(e.absoluteIndex, sectionRefs)
            } ?: return null
        unsent.addLast(QpackEncoderInstruction.Duplicate(relativeIndex))
        return inserted
    }

    /**
     * Apply a decoder-stream instruction (RFC 9204 §4.4) so the Known Received Count tracks what the
     * peer's decoder has processed. Throws [Http3StreamException] with
     * [Http3ErrorCode.QPACK_DECODER_STREAM_ERROR] on an inconsistent acknowledgment.
     */
    public fun receive(instruction: QpackDecoderInstruction) {
        when (instruction) {
            // These two branches are why the counts are typed. This one ADDS a delta; the
            // SectionAck branch below JUMPS to an absolute. With both quantities as bare `Long`s
            // nothing would stop an absolute being added here or a delta being assigned there.
            // `plus` is the only operator that accepts a delta, and it returns an InsertCount.
            is QpackDecoderInstruction.InsertCountIncrement -> {
                val updated = knownReceivedCount + instruction.increment
                if (instruction.increment <= InsertCountDelta.ZERO || updated > table.insertCount) {
                    throw Http3StreamException(Http3Violation.Qpack.QpackInsertCountIncrementPastInserts(instruction.increment))
                }
                knownReceived(updated)
            }
            is QpackDecoderInstruction.SectionAck -> {
                val stream = outstandingSections[instruction.streamId]
                val section =
                    stream?.sections?.removeFirstOrNull()
                        ?: throw Http3StreamException(
                            Http3Violation.Qpack.QpackSectionAckWithoutOutstanding(instruction.streamId),
                        )
                outstandingCount--
                sectionLeft(stream, section)
                // A stream with nothing outstanding keeps no entry, or every stream ever used would.
                if (stream.sections.isEmpty()) streamDone(instruction.streamId, stream)
                for (absolute in section.referencedAbsolutes) releaseRef(absolute)
                if (section.requiredInsertCount > knownReceivedCount) knownReceived(section.requiredInsertCount)
            }
            is QpackDecoderInstruction.StreamCancellation -> {
                cancelled.add(instruction.streamId)
                letGoOf(instruction.streamId)
            }
        }
    }

    /** Lets go of every section on [streamId]: the peer cancelled it, or will never hear of it. */
    internal fun letGoOf(streamId: Http3StreamId) {
        val stream = outstandingSections.remove(streamId) ?: return
        if (stream.blockingRequired > knownReceivedCount.value) {
            blockedAt[slot(stream.blockingRequired)]--
            blockedStreamCount--
        }
        outstandingCount -= stream.sections.size
        stream.sections.forEach { section -> section.referencedAbsolutes.forEach { releaseRef(it) } }
        recycle(stream)
    }

    /** No section is encoded for [streamId] any more: a note that the peer cancelled it goes. */
    internal fun streamOver(streamId: Http3StreamId) = cancelled.remove(streamId)

    /** Drop one reference to the entry at [absolute]; once the count hits 0 it becomes evictable. */
    private fun releaseRef(absolute: Long) {
        val count = entryRefCount[absolute] ?: return
        if (count <= 1) entryRefCount.remove(absolute) else entryRefCount[absolute] = count - 1
    }

    internal companion object {
        /** The most sections remembered as sent and not acknowledged: far more than a peer that reads its answers leaves waiting. */
        internal const val MAX_OUTSTANDING_SECTIONS = 512

        /** The most streams the peer cancelled that are noted for a section still to come. */
        internal const val MAX_CANCELLED_NOTED = 256

        private const val INITIAL_BLOCKED_RING = 16 // a power of two
        private const val MAX_SPARE_STREAMS = 16
    }

    // Prefix upper bound: RIC (≤ ~9 bytes for a 63-bit varint at an 8-bit prefix) + Base (≤ ~9).
    private val prefixUpperBound = 20

    /** A planned field-line representation; sizes/encodes itself given the section [base]. */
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
                // 0 1 N T nameIndex:4 with N=0, T=1 (static name reference) → flags 0x50.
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
                // 0 0 1 N H nameLen:3 with N=0 → flags 0x20 (H supplied by QpackStringLiteral).
                QpackStringLiteral.write(buffer, name, prefixBits = 3, flags = 0x20)
                QpackStringLiteral.write(buffer, value, prefixBits = 7)
            }
        }
    }
}

/** A field section [QpackEncoder.encodeSection] made: [payload] is its HEADERS frame's, the caller's to free. */
@ExperimentalHttpApi
@InternalHttpApi
public class QpackEncodedSection internal constructor(
    public val payload: ReadBuffer,
    internal val streamId: Http3StreamId,
    internal val outstanding: QpackEncoder.OutstandingSection,
) {
    /** Whether the peer's decoder has something to acknowledge or cancel for it. */
    internal val referencesTable: Boolean get() = outstanding.requiredInsertCount > InsertCount.ZERO
}

/**
 * The streams a peer cancelled for which a section may still be encoded (a handler that has not answered yet), so that it references
 * nothing the peer will not let go of again. A stream's note goes when the stream is over. One that comes after that, or names a stream there never
 * was, is indistinguishable here and stays until newer ones push it out: at most [QpackEncoder.MAX_CANCELLED_NOTED] are held, and an id is never used twice, so an
 * old one does no harm.
 */
private class CancelledStreams {
    private var ids = NOTHING
    var count = 0
        private set

    operator fun contains(stream: Http3StreamId): Boolean = count != 0 && at(stream) >= 0

    fun add(stream: Http3StreamId) {
        if (stream in this) return
        if (count == ids.size) {
            if (count == QpackEncoder.MAX_CANCELLED_NOTED) removeAt(0) else ids = ids.copyOf(if (count == 0) FIRST else count * 2)
        }
        ids[count++] = stream.id
    }

    fun remove(stream: Http3StreamId) {
        val at = at(stream)
        if (at >= 0) removeAt(at)
    }

    private fun at(stream: Http3StreamId): Int {
        for (i in 0 until count) if (ids[i] == stream.id) return i
        return -1
    }

    private fun removeAt(at: Int) {
        ids.copyInto(ids, at, at + 1, count)
        count--
    }

    private companion object {
        val NOTHING = LongArray(0)
        const val FIRST = 8 // doubles to the most
    }
}
