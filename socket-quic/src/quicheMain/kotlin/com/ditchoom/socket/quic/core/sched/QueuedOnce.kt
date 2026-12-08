@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.quic.core.observe.Queue
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Whether a [QueuedOnce]'s item sits in its inbox. */
internal enum class ItemQueued { No, Yes }

/**
 * One item handed to the same [WorkInbox] again and again. The item is its own link, so pushing it while it is still
 * queued relinks it and drops every item queued beneath it: here a hand while it is queued is left to the queued run,
 * which calls [running] before it does anything. Lock-free: one atomic state.
 */
@Queue
internal class QueuedOnce<T>(
    private val item: T,
    private val queue: (T) -> Unit,
) {
    private val state = AtomicReference(ItemQueued.No)

    /** Any thread: queues the item, unless it is queued and its run, still to come, does what this hand asks. */
    fun hand() {
        if (state.compareAndSet(ItemQueued.No, ItemQueued.Yes)) queue(item)
    }

    /** The item's run, first: a hand from here on queues it again. */
    fun running() = state.store(ItemQueued.No)
}
