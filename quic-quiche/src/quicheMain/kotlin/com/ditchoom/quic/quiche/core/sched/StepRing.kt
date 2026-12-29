@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.loop.Queue
import kotlinx.coroutines.Runnable
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** What fills a step slot that holds no step. Never run. */
internal object NoStep : Runnable {
    override fun run() = Unit
}

/** What follows a run of slots. */
private sealed interface StepLink {
    /** Nothing yet: the producer writes here. */
    data object Last : StepLink

    /** [slots], for the steps from number [base] on. Made as the ring grows, so one that never does pays nothing for it. */
    class Next(
        val base: Long,
        val slots: StepSlots,
    ) : StepLink
}

/** A run of slots: each index holds a step and the context it was dispatched with. */
@Queue
private class StepSlots(
    val blocks: Array<Runnable>,
    val contexts: Array<CoroutineContext>,
) {
    val mask: Int get() = blocks.size - 1

    /** Written once, by the producer that found this run full, before the first step of the next is there to take. */
    @Volatile
    var next: StepLink = StepLink.Last
        private set

    constructor(capacity: Int) : this(Array(capacity) { NoStep }, Array(capacity) { EmptyCoroutineContext })

    /** The producer only, once: this run is full, and [link] follows it. */
    fun followedBy(link: StepLink.Next) {
        next = link
    }
}

/**
 * A growable ring of coroutine steps with one producer and one consumer, which may be different threads. A step is
 * a slot write and an index store, so the producer allocates only when the ring grows; the consumer clears each slot it
 * took, so a run step is not kept. A full ring grows by a larger one behind it: no step is copied, so each is in one slot
 * only, and the consumer moves on once it took the last of the old one.
 */
@Queue
internal class StepRing {
    private val head = AtomicLong(0L)
    private val tail = AtomicLong(0L)

    /** The producer's: where the next step goes. */
    private var into = StepSlots(INITIAL)

    /** The producer's: the number of the first step that went into [into]. */
    private var intoBase = 0L

    /** The consumer's: where the oldest step is, or was. */
    private var from = into

    /** The producer only. */
    fun push(
        block: Runnable,
        context: CoroutineContext,
    ) {
        val t = tail.load()
        var c = into
        if (t - maxOf(head.load(), intoBase) == c.blocks.size.toLong()) {
            val larger = StepSlots(c.blocks.size * 2)
            c.followedBy(StepLink.Next(base = t, larger))
            intoBase = t
            into = larger
            c = larger
        }
        val at = (t and c.mask.toLong()).toInt()
        c.blocks[at] = block
        c.contexts[at] = context
        tail.store(t + 1)
    }

    /** The consumer only: runs the oldest step through [run] and answers whether there was one. */
    fun takeInto(run: (Runnable, CoroutineContext) -> Unit): Boolean {
        val h = head.load()
        if (h == tail.load()) return false
        val c = slotsOf(h)
        val at = (h and c.mask.toLong()).toInt()
        val block = c.blocks[at]
        val context = c.contexts[at]
        c.blocks[at] = NoStep
        c.contexts[at] = EmptyCoroutineContext
        head.store(h + 1)
        run(block, context)
        return true
    }

    /** The consumer's: the slots that hold step [h], which is there. */
    private fun slotsOf(h: Long): StepSlots =
        when (val next = from.next) {
            is StepLink.Next -> if (h == next.base) next.slots.also { from = it } else from
            is StepLink.Last -> from
        }

    /** Any thread: the steps pushed and not yet taken, at the moment of reading. */
    fun size(): Int = (tail.load() - head.load()).toInt()

    private companion object {
        const val INITIAL = 8
    }
}
