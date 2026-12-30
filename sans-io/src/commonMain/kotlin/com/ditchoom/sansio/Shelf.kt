package com.ditchoom.sansio

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLongArray

/**
 * The places the lane took from the inbox while there was no link: their order, when each is due, and the append each waits for.
 * Made by the first offline pass that takes one, so a session that is never offline has none.
 *
 * The lane owns all of it but two things any thread does: it settles an append ([settle], one compare-and-set on its word) and
 * marks a slot for the lane to look at ([touch]).
 */
internal class Shelf(
    size: Int,
) {
    private val mask = size - 1
    private val slotBits = size.countTrailingZeroBits()

    // The shelved slots, oldest first, as a list linked through the slots: a place leaves from the middle in one step.
    private val after = IntArray(size)
    private val before = IntArray(size) { OUT }
    private var first = NO_SLOT
    private var last = NO_SLOT

    // The shelved slots that have a time, earliest first, equal times in the order shelved: a binary heap. What a pass costs follows
    // what is due in it, not what is queued.
    private val due = LongArray(size) { Due.NEVER }
    private val rank = LongArray(size)
    private var ranks = 0L
    private val heap = IntArray(size)
    private val inHeap = IntArray(size) { OUT }
    private var dated = 0

    /** When the first shelved place is due; [Due.NEVER] when none is. */
    val earliest: Long get() = if (dated == 0) Due.NEVER else due[heap[0]]

    /** Per slot: `append shl 2 or state` of the last append opened there; zero when its place is free. */
    private val appends = AtomicLongArray(size)
    private var opened = 0L

    private val touched = AtomicLongArray((size + Long.SIZE_BITS - 1) / Long.SIZE_BITS)
    private val anyTouched = AtomicInt(0)

    // ── the list, on the lane ───────────────────────────────────────────────────────────────────────────────────────

    fun holds(slot: Int): Boolean = before[slot] != OUT

    /** Puts [slot] last. */
    fun add(slot: Int) {
        before[slot] = last
        after[slot] = NO_SLOT
        rank[slot] = ++ranks
        if (last == NO_SLOT) first = slot else after[last] = slot
        last = slot
    }

    /** Takes [slot] off, if it is on. */
    fun drop(slot: Int) {
        if (!holds(slot)) return
        val a = after[slot]
        val b = before[slot]
        if (b == NO_SLOT) first = a else after[b] = a
        if (a == NO_SLOT) last = b else before[a] = b
        before[slot] = OUT
        date(slot, Due.Never)
    }

    /** Takes every slot off, oldest first. */
    inline fun drain(each: (slot: Int) -> Unit) {
        while (first != NO_SLOT) {
            val slot = first
            drop(slot)
            each(slot)
        }
    }

    /** [slot] is due at [at] from now on. */
    fun date(
        slot: Int,
        at: Due,
    ) {
        due[slot] = at.raw
        val i = inHeap[slot]
        when {
            at.raw != Due.NEVER -> settleIn(slot, if (i == OUT) dated++ else i)
            i != OUT -> {
                val moved = heap[--dated]
                inHeap[slot] = OUT
                if (moved != slot) settleIn(moved, i)
            }
        }
    }

    /**
     * Calls [each] for every slot due by [now], earliest first. The slot it is given has no time any more, so the pass is over whatever [each]
     * makes of it: one that is to be met again gets a new time ([date]), later than [now].
     */
    inline fun due(
        now: Long,
        each: (slot: Int) -> Unit,
    ) {
        while (earliest <= now) {
            val slot = heap[0]
            date(slot, Due.Never)
            each(slot)
        }
    }

    private fun before(
        a: Int,
        b: Int,
    ): Boolean = due[a] < due[b] || due[a] == due[b] && rank[a] < rank[b]

    /** Puts [slot] in the heap where its time belongs, from the free position [from]: up as far as it is earlier, else down. */
    private fun settleIn(
        slot: Int,
        from: Int,
    ) {
        var i = from
        while (i > 0 && before(slot, heap[(i - 1) / 2])) {
            put(heap[(i - 1) / 2], i)
            i = (i - 1) / 2
        }
        while (true) {
            var child = 2 * i + 1
            if (child >= dated) break
            if (child + 1 < dated && before(heap[child + 1], heap[child])) child++
            if (!before(heap[child], slot)) break
            put(heap[child], i)
            i = child
        }
        put(slot, i)
    }

    private fun put(
        slot: Int,
        at: Int,
    ) {
        heap[at] = slot
        inHeap[slot] = at
    }

    // ── appends ─────────────────────────────────────────────────────────────────────────────────────────────────────

    /** Opens an append for the place in [slot]; the one it had open before is superseded. Lane only. */
    fun open(slot: Int): StorePlace {
        val raw = (++opened shl slotBits) or slot.toLong()
        appends.storeAt(slot, raw shl STATE_BITS or OPEN)
        return StorePlace(raw)
    }

    /** The store's answer for [place]. Any thread. */
    fun settle(
        place: StorePlace,
        how: Settlement,
    ): Settle {
        val slot = (place.raw and mask.toLong()).toInt()
        val open = place.raw shl STATE_BITS or OPEN
        if (appends.compareAndSetAt(slot, open, place.raw shl STATE_BITS or if (how == Settlement.Done) DONE else ABANDONED)) {
            touch(slot)
            return Settle.Settled
        }
        return if (appends.loadAt(slot) ushr STATE_BITS == place.raw) Settle.AlreadySettled else Settle.Superseded
    }

    /** The place ([StorePlace.raw]) of the append of [slot], open or settled. Lane only. */
    fun placeAt(slot: Int): Long = appends.loadAt(slot) ushr STATE_BITS

    /** How the append of [slot] went, once; [Settlement.Pending] when it is open, was told, or there is none. Lane only. */
    fun takeSettled(slot: Int): Settlement {
        val word = appends.loadAt(slot)
        val how =
            when (word and STATE_MASK) {
                DONE -> Settlement.Done
                ABANDONED -> Settlement.Abandoned
                else -> return Settlement.Pending
            }
        appends.storeAt(slot, word and STATE_MASK.inv())
        return how
    }

    /** The place in [slot] is given up: whatever its store still answers is superseded. Lane only. */
    fun close(slot: Int) = appends.storeAt(slot, 0L)

    // ── what other threads leave for the lane ───────────────────────────────────────────────────────────────────────

    /** The lane is to look at [slot]: its append was settled or its operation cancelled. Any thread; wake the lane after. */
    fun touch(slot: Int) {
        val word = slot / Long.SIZE_BITS
        val bit = 1L shl (slot % Long.SIZE_BITS)
        while (true) {
            val seen = touched.loadAt(word)
            if (seen and bit != 0L || touched.compareAndSetAt(word, seen, seen or bit)) break
        }
        anyTouched.store(1)
    }

    val isTouched: Boolean get() = anyTouched.load() != 0

    /** Calls [each] for every slot touched since the last call. Lane only. */
    inline fun takeTouched(each: (slot: Int) -> Unit) {
        if (anyTouched.load() == 0) return
        anyTouched.store(0)
        for (word in 0 until touched.size) {
            if (touched.loadAt(word) == 0L) continue
            var bits = touched.exchangeAt(word, 0L)
            while (bits != 0L) {
                each(word * Long.SIZE_BITS + bits.countTrailingZeroBits())
                bits = bits and (bits - 1)
            }
        }
    }

    companion object {
        const val NO_SLOT = -1
        const val OUT = -2

        const val STATE_BITS = 2
        const val STATE_MASK = 3L
        const val OPEN = 1L
        const val DONE = 2L
        const val ABANDONED = 3L
    }
}
