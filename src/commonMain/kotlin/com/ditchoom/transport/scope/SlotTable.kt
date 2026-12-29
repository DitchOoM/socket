package com.ditchoom.transport

import com.ditchoom.sansio.EngineApi
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicIntArray
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The slot an [Owned] holds in its owner's table: its place, and the order it came in. One small object per connection,
 * and the table reuses the slot after the connection leaves, so a steady server allocates none after warm-up.
 */
@EngineApi
class Placed internal constructor(
    internal val owned: Owned,
    internal val sequence: Long,
    internal val slot: Int,
)

/**
 * The owner's registry, lock-free: chunks of 1024 slots, an atomic bump index for fresh slots and a tagged-index free
 * list (one [AtomicLong]: the tag defeats ABA) for freed ones. A slot is `Free -> Placed -> Taken -> Free`: [add] takes a free
 * slot and holds an [Owned] in it, [leave] frees it when the connection ends on its own, [takeAll] takes every held one
 * for the owner's end, [finish] frees a taken one. Nothing here blocks or locks.
 *
 * The owner's end and an [add] meet on this order: [add] writes its slot, then reads the seal; [takeAll] writes the seal, then
 * scans the slots. One of them sees the other, always.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class SlotTable(
    /** Slots per chunk, as a power of two: 1024 here, small where a model check must walk every chunk. */
    private val chunkShift: Int = CHUNK_SHIFT,
) {
    private val chunkSize = 1 shl chunkShift
    private val chunkMask = chunkSize - 1

    private object Free

    private object Taken

    private class Chunk(
        size: Int,
    ) {
        val slots = AtomicArray(Array<Any>(size) { Free })
        val next = AtomicIntArray(size)
    }

    private val directory = AtomicReference(emptyArray<Chunk?>())
    private val bump = AtomicInt(0)

    /** Low 32 bits: the slot at the head of the free list plus one, or 0 when empty. High 32 bits: a tag that grows on every change. */
    private val freeHead = AtomicLong(0L)
    private val sequence = AtomicLong(0L)
    private val live = AtomicInt(0)
    private val sealed = AtomicBoolean(false)

    /** How many are held now. */
    val held: Int get() = live.load()

    /**
     * Holds [owned] in a free slot, or answers null when the owner's end has sealed the table: [owned] is then not held, and
     * nothing will end it for the table. The slot is written before the seal is read; [takeAll] seals before it scans, so an
     * [add] the scan missed sees the seal, and one that sees no seal is scanned. Exactly one of the two holds for every [owned]: it is
     * refused, or it has a place and the owner's end ends it. One that was told both would be ended by the owner while whoever opened it
     * gave it up, and an end that only its run can tell would never come.
     */
    fun add(owned: Owned): Placed? {
        val slot = popFree().let { if (it >= 0) it else bump.fetchAndAdd(1) }
        val chunk = chunk(slot ushr chunkShift)
        val placed = Placed(owned, sequence.fetchAndAdd(1L), slot)
        chunk.slots.storeAt(slot and chunkMask, placed)
        live.fetchAndAdd(1).let { }
        if (!sealed.load()) return placed
        // The end began. Whoever gets the slot decides: taken back here, [owned] is refused; taken by the scan, it is the end's, as one that
        // came a moment earlier is.
        return if (leave(placed)) null else placed
    }

    /** Frees [held]'s slot because its connection ended on its own. False when the owner's end already took it. */
    fun leave(held: Placed): Boolean {
        val chunk = chunk(held.slot ushr chunkShift)
        if (!chunk.slots.compareAndSetAt(held.slot and chunkMask, held, Free)) return false
        live.fetchAndAdd(-1).let { }
        pushFree(held.slot)
        return true
    }

    /** From now on [add] answers null. */
    fun seal() {
        sealed.store(true)
    }

    /** Takes every held slot, in the order the connections came in (oldest first). Placed ones added later see the owner ending. */
    fun takeAll(): List<Placed> {
        seal()
        val end = bump.load()
        val taken = ArrayList<Placed>()
        for (slot in 0 until end) {
            val chunk = chunkIfAny(slot ushr chunkShift) ?: continue
            val index = slot and chunkMask
            val seen = chunk.slots.loadAt(index)
            if (seen is Placed && chunk.slots.compareAndSetAt(index, seen, Taken)) taken.add(seen)
        }
        taken.sortBy { it.sequence }
        return taken
    }

    /** Frees the slot of [held], which [takeAll] took. */
    fun finish(held: Placed) {
        val chunk = chunk(held.slot ushr chunkShift)
        chunk.slots.storeAt(held.slot and chunkMask, Free)
        live.fetchAndAdd(-1).let { }
        pushFree(held.slot)
    }

    /** Slots handed out so far, held or free: what the bump index reached. For tests that pin the memory. */
    val slotsEverUsed: Int get() = bump.load()

    private fun chunkIfAny(index: Int): Chunk? {
        val dir = directory.load()
        return if (index < dir.size) dir[index] else null
    }

    private fun chunk(index: Int): Chunk {
        while (true) {
            val dir = directory.load()
            if (index < dir.size) dir[index]?.let { return it }
            val grown = dir.copyOf(maxOf(index + 1, dir.size * 2))
            grown[index] = Chunk(chunkSize)
            // A lost race wastes one chunk; the winner's directory is read again on the next pass.
            if (directory.compareAndSet(dir, grown)) return grown[index]!!
        }
    }

    private fun pushFree(slot: Int) {
        val chunk = chunk(slot ushr chunkShift)
        while (true) {
            val head = freeHead.load()
            chunk.next.storeAt(slot and chunkMask, (head and LOW).toInt())
            val tag = (head ushr 32) + 1
            if (freeHead.compareAndSet(head, (tag shl 32) or (slot + 1).toLong())) return
        }
    }

    private fun popFree(): Int {
        while (true) {
            val head = freeHead.load()
            val top = (head and LOW).toInt()
            if (top == 0) return -1
            val slot = top - 1
            val following = chunk(slot ushr chunkShift).next.loadAt(slot and chunkMask)
            val tag = (head ushr 32) + 1
            if (freeHead.compareAndSet(head, (tag shl 32) or following.toLong())) return slot
        }
    }

    companion object {
        const val CHUNK_SHIFT = 10
        private const val LOW = 0xFFFFFFFFL
    }
}
