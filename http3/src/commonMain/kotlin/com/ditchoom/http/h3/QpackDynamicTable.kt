package com.ditchoom.http.h3

/**
 * The QPACK dynamic table (RFC 9204 §3.2): an insertion-ordered set of header field entries shared
 * by an encoder and the peer's decoder. This is the raw data structure — one instance per direction
 * (the client's encoder table mirrors the server's decoder; the client's decoder table is built from
 * the server's encoder-stream instructions). The stateful `QpackEncoder`/`QpackDecoder` layer the
 * protocol on top.
 *
 * **Indexing (RFC 9204 §3.2.4):** every insertion gets a monotonically increasing *absolute index*
 * starting at 0; [insertCount] is the number of insertions so far (the absolute index the next
 * insert will take), and the newest live entry has absolute index `insertCount - 1`. Evicted entries
 * keep their absolute indices "spent" — lookups for them return null.
 *
 * **Size accounting (RFC 9204 §3.2.1):** an entry's size is `name + value` octets + 32; [size] is the
 * sum over live entries and must never exceed [capacity]. [capacity] is set at runtime via
 * [setCapacity] (the Set Dynamic Table Capacity instruction) and is bounded by [maxCapacity] — the
 * `SETTINGS_QPACK_MAX_TABLE_CAPACITY` ceiling negotiated for this direction. The table starts at
 * capacity 0 (empty, unusable) until the encoder raises it.
 */
internal class QpackDynamicTable(
    /** The `SETTINGS_QPACK_MAX_TABLE_CAPACITY` ceiling for this direction; [capacity] may not exceed it. */
    val maxCapacity: Long,
) {
    /** A live dynamic-table entry with its absolute index (RFC 9204 §3.2.4). */
    data class Entry(
        val absoluteIndex: Long,
        // One object for every section that references it.
        val field: QpackHeaderField,
        val size: Long,
    ) {
        val name: String get() = this.field.name
        val value: String get() = this.field.value
    }

    private val entries = ArrayDeque<Entry>() // oldest (lowest absolute index) at the front

    private var _capacity = 0L
    private var _insertCount = 0L
    private var _size = 0L

    /** Current maximum table size in octets (≤ [maxCapacity]); 0 until [setCapacity] raises it. */
    val capacity: Long get() = _capacity

    /**
     * Total insertions so far — the absolute index the next inserted entry will take (RFC 9204 §3.2.4).
     *
     * Typed as [InsertCount] because that is what it is compared and assigned against everywhere
     * outside this class. The backing `_insertCount` stays a `Long`: inside here it doubles as the
     * next absolute *index*, and index arithmetic is a different quantity from a count.
     */
    val insertCount: InsertCount get() = InsertCount(_insertCount)

    /** Current table size in octets (sum of live [Entry.size]); always ≤ [capacity]. */
    val size: Long get() = _size

    /** Number of live entries. */
    val entryCount: Int get() = entries.size

    /**
     * `MaxEntries = floor(maxCapacity / 32)` (RFC 9204 §4.5.1.1) — the constant used to wrap the
     * Required Insert Count in the field-section prefix. Based on the negotiated ceiling, not [capacity].
     */
    val maxEntries: Long get() = maxCapacity / QPACK_ENTRY_OVERHEAD

    /**
     * Apply a Set Dynamic Table Capacity instruction (RFC 9204 §3.2.3 / §4.3.1). Evicts oldest entries
     * until [size] ≤ [newCapacity]. Returns false if [newCapacity] exceeds [maxCapacity] (a protocol
     * error the caller maps to QPACK_ENCODER_STREAM_ERROR); the table is left unchanged in that case.
     */
    fun setCapacity(newCapacity: Long): Boolean {
        if (newCapacity < 0 || newCapacity > maxCapacity) return false
        _capacity = newCapacity
        evictToFit(0)
        return true
    }

    /**
     * Insert (name, value) as the newest entry, evicting oldest entries as needed (RFC 9204 §3.2.2).
     * Returns the new entry's absolute index, or null if it can never fit ([size] of the entry exceeds
     * [capacity]) — a protocol error for the caller. Eviction here is unconditional; the caller
     * (`QpackEncoder`) is responsible for not inserting when it would evict a still-referenced entry.
     */
    fun insert(
        name: String,
        value: String,
    ): Long? {
        val entrySize = qpackEntrySize(name, value)
        return if (entrySize > _capacity) null else add(QpackHeaderField(name, value), entrySize)
    }

    /** Inserts [entry], one of this table's, once more as the newest (RFC 9204 §4.3.4), evicting as [insert] does: it was in the table, so it fits. Its field and its size are the old one's. */
    fun duplicate(entry: Entry): Long = add(entry.field, entry.size)

    private fun add(
        field: QpackHeaderField,
        entrySize: Long,
    ): Long {
        evictToFit(entrySize)
        val absolute = _insertCount
        entries.addLast(Entry(absolute, field, entrySize))
        _size += entrySize
        _insertCount++
        return absolute
    }

    /**
     * Insert [field] as the newest entry, evicting oldest entries to make room — but **only if
     * every entry that would have to be evicted satisfies [isEvictable]** (RFC 9204 §2.1.3: an entry
     * may not be evicted while an outstanding field section still references it). Checks the full
     * eviction set against the predicate *before* mutating, so a refusal leaves the table untouched.
     * Returns the new entry's absolute index, or null if it can never fit (entry > [capacity]) or the
     * eviction it requires is unsafe. The eviction order (oldest-first, to fit exactly this entry) is
     * identical to [insert], so a safe insert here matches what the peer's decoder will evict.
     */
    fun insertIfEvictable(
        field: QpackHeaderField,
        isEvictable: (Entry) -> Boolean,
    ): Long? {
        val entrySize = qpackEntrySize(field.name, field.value)
        if (entrySize > _capacity) return null
        // Walk the oldest entries that must go to fit `entrySize`; bail if any is still referenced.
        var remaining = _size
        var evictCount = 0
        while (remaining + entrySize > _capacity) {
            val candidate = entries[evictCount] // exists: entrySize ≤ capacity guarantees room after full drain
            if (!isEvictable(candidate)) return null
            remaining -= candidate.size
            evictCount++
        }
        repeat(evictCount) { _size -= entries.removeFirst().size }
        val absolute = _insertCount
        entries.addLast(Entry(absolute, field, entrySize))
        _size += entrySize
        _insertCount++
        return absolute
    }

    /** True if lowering [capacity] to [newCapacity] would evict only entries [isEvictable] accepts (RFC 9204 §4.3.1). */
    fun canShrinkTo(
        newCapacity: Long,
        isEvictable: (Entry) -> Boolean,
    ): Boolean {
        var remaining = _size
        var i = 0
        while (remaining > newCapacity) {
            val candidate = entries[i++]
            if (!isEvictable(candidate)) return false
            remaining -= candidate.size
        }
        return true
    }

    private fun evictToFit(incoming: Long) {
        while (_size + incoming > _capacity && entries.isNotEmpty()) {
            _size -= entries.removeFirst().size
        }
    }

    /** True if a duplicate of the live entry [absoluteIndex] fits without evicting any. */
    fun canDuplicateWithoutEviction(absoluteIndex: Long): Boolean = _size + getByAbsolute(absoluteIndex)!!.size <= _capacity

    /** The live entry at [absoluteIndex], or null if it was evicted or never inserted. */
    fun getByAbsolute(absoluteIndex: Long): Entry? {
        val oldest = entries.firstOrNull() ?: return null
        if (absoluteIndex < oldest.absoluteIndex || absoluteIndex >= _insertCount) return null
        return entries[(absoluteIndex - oldest.absoluteIndex).toInt()]
    }

    /** True if [absoluteIndex] is currently live (not evicted, already inserted). */
    fun isLive(absoluteIndex: Long): Boolean = getByAbsolute(absoluteIndex) != null

    /** Absolute index of the lowest entry whose name AND value match, or null (newest-first preference). */
    fun findExact(
        name: String,
        value: String,
    ): Long? {
        for (i in entries.lastIndex downTo 0) {
            val entry = entries[i]
            if (entry.name == name && entry.value == value) return entry.absoluteIndex
        }
        return null
    }

    /** Absolute index of an entry whose name matches (any value), or null (newest-first preference). */
    fun findName(name: String): Long? = entries.lastOrNull { it.name == name }?.absoluteIndex

    /**
     * True if the live entry [absoluteIndex] sits in the **draining region** (RFC 9204 §2.1.1.1): the
     * oldest entries occupying the bottom 1/[DRAINING_RESERVE_DIVISOR] of [capacity]. An encoder avoids
     * pinning draining entries (so they stay evictable) and instead refreshes a still-useful one via a
     * Duplicate (§2.1.3). Position-based on [capacity], so it measures closeness to the eviction edge —
     * the caller decides whether the table is also under enough pressure to act on it.
     */
    fun isDraining(absoluteIndex: Long): Boolean {
        val threshold = _capacity / DRAINING_RESERVE_DIVISOR
        if (threshold <= 0) return false
        var cumulative = 0L
        for (entry in entries) { // oldest (lowest absolute index) first
            cumulative += entry.size
            if (entry.absoluteIndex == absoluteIndex) return cumulative <= threshold
            if (cumulative > threshold) return false // past the draining region; the target is newer
        }
        return false // not a live entry
    }

    companion object {
        /** The draining region is the oldest `capacity / DRAINING_RESERVE_DIVISOR` octets (RFC 9204 §2.1.1.1). */
        private const val DRAINING_RESERVE_DIVISOR = 8L
    }
}
