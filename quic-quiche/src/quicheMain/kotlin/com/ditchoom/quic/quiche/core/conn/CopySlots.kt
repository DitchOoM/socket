@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.io.loop.Pool
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.io.loop.pool.Pooled
import com.ditchoom.quic.quiche.core.udp.MadeMemory
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/** What [CopySlots.take] found: a [CopySlot] with its memory, which is its own answer, or why there is none. */
internal sealed interface CopyTake {
    /** Every slot is in use. */
    data object Empty : CopyTake

    /** A slot was free but its memory could not be made; it went back. */
    data object NoMemory : CopyTake
}

/** A slot's place in [CopySlots]: the [CopySlot] made there, or nothing made yet. */
internal sealed interface CopyPlace {
    data object Unmade : CopyPlace
}

/** Whose a slot's memory is: the loop's, freed with the loop's other memory, or made on the slot's first use and freed by [CopySlots.close]. */
internal enum class CopyMemory { Loops, MadeOnUse }

/** Whether the loop still lends its copy slots, or has stopped and frees each as it comes back. */
internal enum class CopyLife { Lending, Stopped }

/** A copy slot's place in the free list; the slot itself is made on its first use. */
internal class CopyToken(
    index: Int,
) : Pooled(index)

/**
 * The copy slots of one loop, [cap] of them: the loop's own [eager] memory first, then slots whose memory is made by
 * [make] the first time the loop takes one with every earlier slot in use, and kept, so a slot given back is taken
 * again without allocating. At most [cap] × the slot's size is ever held. [close] frees the memory made on use, each
 * slot's once, and only a slot in the free list: one still lent is freed by its [give] after the close.
 *
 * [eager] holds at most [cap] slots. The free list hands out tokens; whoever took a token alone reads or writes its
 * entry, so the entries need no atomic. Only the loop thread takes; any thread gives.
 */
@Pool
internal class CopySlots(
    eager: List<NativeBytes>,
    val cap: Int,
    private val make: () -> MadeMemory,
    private val free: (NativeBytes) -> Unit = NativeBytes::free,
) {
    // The free list pops the highest index first: the loop's own memory sits there, taken before any slot is made.
    private val firstEager = cap - eager.size
    private val tokens = FixedPool(cap) { CopyToken(it) }
    private val entries = Array(cap) { index -> placeAt(index, eager) }
    private val life = AtomicReference(CopyLife.Lending)

    /**
     * The changes of how much memory this loop made on use: one is begun before a slot's memory is made or freed and ended
     * after the slot is entered or cleared. A reader that sees the same [Changes] with none in flight before and after it read
     * the pool's count and [madeOnUse] knows neither moved in between, so the two are one value.
     */
    private val begun = AtomicLong(0)
    private val ended = AtomicLong(0)

    /** Loop thread: a free slot, its memory made now if it has none yet. */
    fun take(): CopyTake {
        val token = tokens.take({ it }, { return CopyTake.Empty })
        return when (val entry = entries[token.index]) {
            is CopySlot -> entry
            is CopyPlace.Unmade -> {
                begun.incrementAndFetch().let { }
                try {
                    when (val made = make()) {
                        is MadeMemory.Made -> slotAt(token.index, made.bytes, CopyMemory.MadeOnUse).also { entries[token.index] = it }
                        is MadeMemory.Failed -> CopyTake.NoMemory.also { tokens.give(token) }
                    }
                } finally {
                    ended.incrementAndFetch().let { }
                }
            }
        }
    }

    /** Any thread: [slot] is free again; after [close], its memory goes now. */
    fun give(slot: CopySlot) {
        tokens.give(tokens[slot.index])
        if (life.load() == CopyLife.Stopped) drain()
    }

    /** The loop's memory is let go: every free slot's made memory is freed now, a lent one's when it is given back. */
    fun close() {
        life.store(CopyLife.Stopped)
        drain()
    }

    /** Slots free now. Diagnostics and tests: it can be stale by the time it returns. */
    fun available(): Int = tokens.available()

    /** Slots whose memory was made on use, free or lent. Diagnostics and tests; read it between two equal [Changes] with none in flight. */
    fun madeOnUse(): Int = entries.count { it is CopySlot && it.memory == CopyMemory.MadeOnUse }

    /** See [Changes]. Diagnostics and tests. */
    fun changes(): Changes {
        val done = ended.load()
        return Changes(begun.load(), done)
    }

    /** How many changes of the memory made on use have begun and how many have ended: equal when none is in flight. */
    data class Changes(
        val begun: Long,
        val ended: Long,
    ) {
        val inFlight: Boolean get() = begun != ended
    }

    /** The slot at [index] once made: tests that read what a copy wrote. */
    operator fun get(index: Int): CopyPlace = entries[index]

    /** Takes every free token for good, freeing the memory made on use: the taker of a token is its only freer. */
    private fun drain() {
        while (true) {
            val token = tokens.take({ it }, { return })
            begun.incrementAndFetch().let { }
            try {
                when (val entry = entries[token.index]) {
                    is CopySlot -> if (entry.memory == CopyMemory.MadeOnUse) free(entry.bytes)
                    is CopyPlace.Unmade -> Unit
                }
                entries[token.index] = CopyPlace.Unmade
            } finally {
                ended.incrementAndFetch().let { }
            }
        }
    }

    /** The loop's own memory at the top [eager] places, taken first; nothing made yet below them. */
    private fun placeAt(
        index: Int,
        eager: List<NativeBytes>,
    ): CopyPlace = if (index >= firstEager) slotAt(index, eager[index - firstEager], CopyMemory.Loops) else CopyPlace.Unmade

    private fun slotAt(
        index: Int,
        bytes: NativeBytes,
        memory: CopyMemory,
    ): CopySlot = CopySlot(index, bytes, memory, this)
}
