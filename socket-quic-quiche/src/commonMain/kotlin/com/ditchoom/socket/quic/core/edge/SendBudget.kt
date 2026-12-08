@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.observe.Published
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The bytes a connection's streams have queued and quiche has not taken, held to [most] together: past it a stream
 * queues no more than its own [reserve], so what one connection holds is bounded by [most] and a reserve a stream.
 *
 * Nobody waits for the budget itself. A stream that may not queue has more than half its reserve queued, so it is
 * woken by its own bytes leaving, and a stream stuck behind its peer's flow control delays no other.
 *
 * Any thread. Exact: each byte is counted once when queued, and uncounted once when quiche takes it or its queue closes.
 */
@Published
internal class SendBudget(
    private val most: Int = SEND_BUDGET,
    private val reserve: Int = SEND_RESERVE,
) {
    private val used = AtomicInt(0)

    /** The bytes counted now. */
    fun used(): Int = used.load()

    fun queued(bytes: Int) {
        used.addAndFetch(bytes)
    }

    fun gone(bytes: Int) {
        used.addAndFetch(-bytes)
    }

    /** The bytes a stream with [queued] of its own may add now; none when it is not more than zero. */
    fun room(queued: Int): Int = maxOf(reserve - queued, minOf(OUTBOX_CAPACITY - queued, most - used.load()))

    /** Whether a stream with [queued] of its own is worth waking for room. */
    fun roomy(queued: Int): Boolean = queued < reserve / 2 || minOf(OUTBOX_CAPACITY - queued, most - used.load()) >= OUTBOX_LOW_WATER
}

/**
 * The bytes one connection's streams queue together, 1 MiB: sixteen streams' [OUTBOX_CAPACITY], and 0.8 ms of sending at
 * 10 Gbit/s, several times what the loop takes to come back for more, so it is the streams' own bounds that a busy
 * connection meets. Without it a thousand stuck streams held 64 MiB; with it, 5 MiB.
 */
internal const val SEND_BUDGET = 16 * OUTBOX_CAPACITY

/** What every stream may queue whatever the others have. */
internal const val SEND_RESERVE = 4_096
