@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.loop.Queue
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What waits for the loop's next pass: made once, and handed over again and again, never while it is queued. */
internal fun interface NextPass {
    /** Any thread. */
    fun submit()
}

/** Whether a [QueuedOnce]'s item sits in its inbox. */
internal enum class ItemQueued { No, Yes }

/**
 * One item handed to the same [WorkInbox] again and again. The item is its own link, so pushing it while it is still
 * queued relinks it and drops every item queued beneath it: here a hand while it is queued is left to the queued run,
 * which calls [running] before it does anything. Lock-free: one atomic state.
 */
@Queue
internal class QueuedOnce<T>(
    val item: T,
) {
    private val state = AtomicReference(ItemQueued.No)

    /**
     * Any thread: calls [queue] with the item, unless it is queued and its run, still to come, does what this hand asks.
     * Inline, so a [queue] naming a method is no object made for each owner of a [QueuedOnce].
     */
    inline fun hand(queue: (T) -> Unit) {
        if (claims()) queue(item)
    }

    /** Whether this hand queues the item: it was not queued, and now is. */
    fun claims(): Boolean = state.compareAndSet(ItemQueued.No, ItemQueued.Yes)

    /** The item's run, first: a hand from here on queues it again. */
    fun running() = state.store(ItemQueued.No)
}
