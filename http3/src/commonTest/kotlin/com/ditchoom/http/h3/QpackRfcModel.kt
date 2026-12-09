package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The rules of RFC 9204 §2.1 and §3.2 that an encoder is held to, kept as plain counts: the insertions made, the Known
 * Received Count, the entries and their sizes, and the references each field section out still has. It reads what the
 * encoder sends (its instructions and its sections' bytes) and shares no code with it, so a rule it breaks is found
 * here, not agreed with.
 */
internal class QpackRfcModel(
    private val maxCapacity: Long,
) {
    private class Entry(
        val absolute: Long,
        val size: Long,
    )

    private class Section(
        val requiredInsertCount: Long,
        val references: List<Long>,
    )

    private val entries = ArrayDeque<Entry>()
    private var capacity = 0L
    var inserted = 0L
        private set
    var knownReceived = 0L
        private set
    private val outstanding = HashMap<Long, ArrayDeque<Section>>()

    /** Entries the model let a [SetCapacity] or an insertion evict that §2.1.1 does not allow. */
    val violations = mutableListOf<String>()

    /** References made to the dynamic table by the sections read so far. */
    var dynamicReferences = 0
        private set

    val capacityNow: Long get() = capacity
    val live: Int get() = entries.size

    fun streamsWithSections(): List<Long> = outstanding.keys.sorted()

    private fun evictable(entry: Entry): Boolean =
        entry.absolute < knownReceived && outstanding.values.none { sections -> sections.any { entry.absolute in it.references } }

    private fun evictFor(
        incoming: Long,
        what: String,
    ) {
        var size = entries.sumOf { it.size }
        while (size + incoming > capacity && entries.isNotEmpty()) {
            val victim = entries.removeFirst()
            if (!evictable(victim)) {
                violations += "$what evicted entry ${victim.absolute}: acknowledged=${victim.absolute < knownReceived}, " +
                    "referenced=${outstanding.values.any { s -> s.any { victim.absolute in it.references } }} " +
                    "(known received $knownReceived)"
            }
            size -= victim.size
        }
    }

    /** What the encoder put on its encoder stream. */
    fun sent(instruction: QpackEncoderInstruction) {
        when (instruction) {
            is QpackEncoderInstruction.SetCapacity -> {
                assertTrue(instruction.capacity <= maxCapacity, "capacity ${instruction.capacity} over the ceiling $maxCapacity")
                capacity = instruction.capacity
                evictFor(0, "SetCapacity")
            }
            is QpackEncoderInstruction.InsertWithNameRef ->
                insert(sizeOf(QpackStaticTable.entry(instruction.nameIndex.toInt()).name, instruction.value), "insert")
            is QpackEncoderInstruction.InsertWithLiteralName -> insert(sizeOf(instruction.name, instruction.value), "insert")
            is QpackEncoderInstruction.Duplicate -> {
                val source = entries.first { it.absolute == inserted - 1 - instruction.index }
                insert(source.size, "duplicate")
            }
        }
    }

    private fun sizeOf(
        name: String,
        value: String,
    ) = name.encodeToByteArray().size + value.encodeToByteArray().size + 32L

    private fun insert(
        size: Long,
        what: String,
    ) {
        assertTrue(size <= capacity, "an entry of $size over the capacity $capacity")
        evictFor(size, what)
        entries.addLast(Entry(inserted++, size))
    }

    /**
     * A field section the encoder made on [streamId], whose instructions have all been [sent]: reads its references (checking
     * each is to an entry still in the table and below the Required Insert Count) and holds them until it is acknowledged.
     * Returns how many fields it holds and how many of those it gives by a dynamic reference.
     */
    fun section(
        streamId: Long,
        payload: ReadBuffer,
    ): Pair<Int, Int> {
        val bytes = ByteArray(payload.remaining()) { payload.get(payload.position() + it) }
        payload.freeIfNeeded()
        var at = 0

        fun integer(
            first: Int,
            prefix: Int,
        ): Long {
            val mask = (1 shl prefix) - 1
            var value = (first and mask).toLong()
            if (value < mask) return value
            var shift = 0
            while (true) {
                val b = bytes[at++].toInt() and 0xFF
                value += (b and 0x7F).toLong() shl shift
                shift += 7
                if (b and 0x80 == 0) return value
            }
        }

        fun next() = bytes[at++].toInt() and 0xFF

        fun skipString(
            first: Int,
            prefix: Int,
        ) {
            val length = integer(first, prefix).toInt() // read first: it moves `at` too
            at += length
        }

        val encodedCount = integer(next(), 8)
        val baseFirst = next()
        val deltaBase = integer(baseFirst, 7)
        val references = mutableListOf<Long>()
        var fields = 0
        var base = -1L
        val ranges = 2 * (maxCapacity / 32)
        // The largest count not above the insertions made that wraps to what is on the wire (§4.5.1.1).
        val required =
            if (encodedCount == 0L) {
                0L
            } else {
                val residue = encodedCount - 1
                var candidate = (inserted / ranges) * ranges + residue
                if (candidate > inserted) candidate -= ranges
                candidate
            }
        base = if (baseFirst and 0x80 == 0) required + deltaBase else required - deltaBase - 1
        while (at < bytes.size) {
            val first = next()
            fields++
            when {
                first and 0x80 != 0 -> {
                    val index = integer(first, 6)
                    if (first and 0x40 == 0) references += base - 1 - index
                }
                first and 0x40 != 0 -> {
                    val index = integer(first, 4)
                    if (first and 0x10 == 0) references += base - 1 - index
                    skipString(next(), 7)
                }
                first and 0x20 != 0 -> {
                    skipString(first, 3)
                    skipString(next(), 7)
                }
                first and 0x10 != 0 -> references += base + integer(first, 4)
                else -> {
                    references += base + integer(first, 3)
                    skipString(next(), 7)
                }
            }
        }
        val dynamic = references.size
        dynamicReferences += dynamic
        val expected = if (references.isEmpty()) 0L else references.max() + 1
        assertEquals(expected, required, "Required Insert Count is one past the newest entry the section references")
        for (absolute in references) {
            assertTrue(
                entries.any { it.absolute == absolute },
                "section on stream $streamId references entry $absolute, which is not in the table",
            )
        }
        if (required > 0) outstanding.getOrPut(streamId) { ArrayDeque() }.addLast(Section(required, references))
        return fields to dynamic
    }

    /** The decoder's Section Acknowledgment for [streamId]'s oldest section: [knownReceived] rises to its Required Insert Count. */
    fun acknowledge(streamId: Long) {
        val sections = outstanding.getValue(streamId)
        val section = sections.removeFirst()
        if (sections.isEmpty()) outstanding.remove(streamId)
        if (section.requiredInsertCount > knownReceived) knownReceived = section.requiredInsertCount
    }

    fun cancel(streamId: Long) {
        outstanding.remove(streamId)
    }

    fun increment(by: Long) {
        knownReceived += by
        assertTrue(knownReceived <= inserted)
    }

    /** What the new section-by-section blocking rule says (§2.1.2): streams with a section above the Known Received Count. */
    fun blockedStreams(): Int = outstanding.values.count { sections -> sections.any { it.requiredInsertCount > knownReceived } }
}
