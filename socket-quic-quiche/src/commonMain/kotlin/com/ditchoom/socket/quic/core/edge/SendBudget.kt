@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.core.observe.Queue
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What one connection may queue and quiche has not taken: it starts at [start], grows toward [most] while the peer
 * keeps up, and falls back toward [floor] while it does not. The [floor] is always the connection's own; what is above
 * it is held from the process-wide [SendTotal], in one grant, and given back once the queue is down to the floor.
 */
internal class SendLimits(
    val floor: Int,
    val start: Int,
    val most: Int,
) {
    companion object {
        val Default = SendLimits(SEND_FLOOR, SEND_START, SEND_MOST)

        /** A limit that never moves: the connection holds exactly [most]. */
        fun fixed(most: Int) = SendLimits(most, most, most)
    }
}

/** What the loop saw of a stream's drain, for [SendBudget.drained]. */
internal enum class Drain { KeptUp, Stuck }

/**
 * The bytes a connection's streams have queued and quiche has not taken, held to the connection's current limit
 * together: past it a stream queues no more than its own [reserve], so what one connection holds is bounded by that
 * limit and a reserve a stream.
 *
 * The limit moves by what the loop sees ([drained]): a drain that took everything while the queue was over half the
 * limit doubles it, and one in which quiche took nothing, with the queue over half the limit, halves it. quiche takes
 * no more than its congestion window leaves and the peer's flow control allows, and keeps its copy until acked, so a
 * queue here only has to bridge the loop's next turn, and a small one costs a long path nothing.
 *
 * Nobody waits for the budget itself. A stream that may not queue has more than half its reserve queued, so it is
 * woken by its own bytes leaving, and a stream stuck behind its peer's flow control delays no other. Nor does anybody
 * wait for the [total]: when it has nothing to give the connection keeps its floor and its streams their reserves.
 *
 * Any thread, except [drained] and the limit's moves, which are the loop's. Exact: each byte is counted once when
 * queued, and uncounted once when quiche takes it or its queue closes; each byte of the total is held once.
 */
@Queue
internal class SendBudget(
    private val limits: SendLimits = SendLimits.Default,
    private val reserve: Int = SEND_RESERVE,
    private val total: SendTotal = SendTotal.Process,
) {
    /** A budget whose limit never moves, so it takes nothing from its own total: what a test of the queue's bound wants. */
    constructor(most: Int, reserve: Int = SEND_RESERVE) : this(SendLimits.fixed(most), reserve, SendTotal(SEND_TOTAL))

    private val used = AtomicInt(0)

    /** The limit now, written by the loop only. */
    private val limit = AtomicInt(limits.start)

    /** The bytes held from the total, below [CLOSED]; changed by any thread. */
    private val claim = AtomicLong(0L)

    /** The bytes counted now. */
    fun used(): Int = used.load()

    /** The limit now. */
    fun limit(): Int = limit.load()

    /** The bytes held from the total now: zero once closed. */
    fun claimed(): Int = if ((claim.load() and CLOSED) != 0L) 0 else claim.load().toInt()

    fun queued(bytes: Int) {
        used.addAndFetch(bytes)
    }

    fun gone(bytes: Int) {
        used.addAndFetch(-bytes)
    }

    /** The bytes a stream with [queued] of its own may add now; none when it is not more than zero. */
    fun room(queued: Int): Int = maxOf(reserve - queued, minOf(OUTBOX_CAPACITY - queued, spare()))

    /** Whether a stream with [queued] of its own is worth waking for room: its reserve, or a share worth the wake. */
    fun roomy(queued: Int): Boolean = queued < reserve / 2 || minOf(OUTBOX_CAPACITY - queued, spare()) >= OUTBOX_LOW_WATER

    /** What the limit leaves, asking the total for what the limit needs above the floor once the queue is half the floor: small messages never ask. */
    private fun spare(): Int {
        val lim = limit.load()
        val held = limits.floor + claimed()
        if (lim > held && used.load() * 2 >= held) claimMore(lim - held)
        return minOf(lim, limits.floor + claimed()) - used.load()
    }

    private fun claimMore(want: Int) {
        val got = total.take(want)
        if (got == 0) return
        while (true) {
            val now = claim.load()
            if ((now and CLOSED) != 0L) return total.give(got)
            if (claim.compareAndSet(now, now + got)) return
        }
    }

    /** Down to [keep] held bytes: what is above it goes back to the total. */
    private fun trimTo(keep: Int) {
        while (true) {
            val now = claim.load()
            if ((now and CLOSED) != 0L || now <= keep) return
            if (claim.compareAndSet(now, keep.toLong())) return total.give((now - keep).toInt())
        }
    }

    /**
     * Loop: a stream's drain ended, [how]. The limit moves only while the queue is over half of it, so a stream that
     * sends little neither grows it nor cuts it; a queue down to the floor gives what it held back to the total.
     */
    fun drained(
        how: Drain,
        pressed: Boolean,
    ) {
        val lim = limit.load()
        when (how) {
            Drain.KeptUp -> if (pressed && lim < limits.most) limit.store(minOf(limits.most, lim * 2))
            Drain.Stuck -> if (pressed && lim > limits.floor) limit.store(maxOf(limits.floor, lim / 2))
        }
        trimTo(if (used.load() <= limits.floor) 0 else limit.load() - limits.floor)
    }

    /** Loop: whether the queue is over half the limit, read before a drain. */
    fun pressed(): Boolean = used.load() * 2 >= limit.load()

    /** The connection ended: what it held goes back to the total, and it takes nothing more. */
    fun close() {
        val was = claim.exchange(CLOSED)
        if ((was and CLOSED) == 0L && was > 0L) total.give(was.toInt())
    }

    private companion object {
        const val CLOSED = 1L shl 40
    }
}

/**
 * The bytes all connections of a process may queue above their floors together. Taken in grants, a connection's whole
 * need at once, and given back once its queue is down to the floor, so a send does not touch it. Any thread.
 */
@Published
internal class SendTotal(
    capacity: Long,
) {
    private val free = AtomicLong(capacity)

    /** What the total has left. */
    fun free(): Long = free.load()

    /** Up to [want] bytes, as many as there are; zero when there are none. */
    fun take(want: Int): Int {
        while (true) {
            val now = free.load()
            val got = minOf(want.toLong(), now).toInt()
            if (got <= 0) return 0
            if (free.compareAndSet(now, now - got)) return got
        }
    }

    fun give(bytes: Int) {
        free.addAndFetch(bytes.toLong())
    }

    companion object {
        /** Every connection of the process. */
        val Process = SendTotal(SEND_TOTAL)
    }
}

/** What one connection queues at least, whatever the process holds: the bound nobody else's bytes lower. */
internal const val SEND_FLOOR = 16 * 1024

/** What a connection may queue when it begins. */
internal const val SEND_START = 64 * 1024

/** The most one connection may queue, 1 MiB: sixteen streams' [OUTBOX_CAPACITY]. */
internal const val SEND_MOST = 16 * OUTBOX_CAPACITY

/** The bytes above their floors that every connection of the process may queue together, 256 MiB. */
internal const val SEND_TOTAL = 256L * 1024 * 1024

/**
 * What every stream may queue whatever the others have, half of [OUTBOX_CAPACITY]: past the limit a stream is refilled in
 * pieces of at least half of it, so many streams that share a small limit are woken for 16 KiB and more, not for the 2
 * KiB a small reserve gives. 64 streams of bulk sends park 3764 times for 64 MiB at 16 KiB and 2146 at 32 KiB.
 */
internal const val SEND_RESERVE = 32 * 1024
