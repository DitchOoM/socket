@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.observe.Queue
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch

/**
 * What one connection's streams may queue and quiche has not taken. Normally each stream queues up to its own
 * [OUTBOX_CAPACITY], as it always did, and a send reads one word of this and touches nothing else. The connection's
 * loop counts the bytes its streams queued and quiche took ([charged], [took]), claims them from the process-wide
 * [SendTotal] in coarse steps, and once the total is more than [TIGHTEN_AT_PERCENT] full it tightens: the
 * connection's own limit falls from [TIGHT_FROM] toward [SEND_MINIMUM] as the total fills, so the connections with the
 * most queued are cut first and the ones with little are not touched. Its streams share that limit: each may queue
 * its share of it, never below [STREAM_LEAST], and a stream with nothing queued may start with [NEWCOMER] while the
 * connection has headroom. When there is none it waits, in line ([StarvedLine]), and is woken by the loop as bytes
 * leave, as many as the room is worth, first come first.
 *
 * Nothing is dropped and nobody waits on a wait: a stream stuck behind its peer's flow control holds its share and
 * delays no other connection, and a connection at its minimum holds [SEND_MINIMUM], not a minimum a stream.
 *
 * Senders read [room] and [roomy], which are loads. The loop alone moves the counts, except [took] by whoever frees
 * a closed queue; the counts are atomics for that one.
 */
@Queue
internal class SendBudget(
    private val total: SendTotal = SendTotal.Process,
) {
    private val used = AtomicInt(0)
    private val active = AtomicInt(0)

    /** The bytes held from the total, in steps. */
    private val claim = AtomicInt(0)

    /** What one stream may queue: [OUTBOX_CAPACITY] until the connection tightens. */
    private val streamLimit = AtomicInt(OUTBOX_CAPACITY)

    /** What the connection may still admit once tightened; unused while [streamLimit] is [OUTBOX_CAPACITY]. */
    private val headroom = AtomicInt(0)
    private val line = StarvedLine()

    /** The bytes counted now. */
    fun used(): Int = used.load()

    /** The bytes held from the total now. */
    fun claimed(): Int = claim.load()

    /** What one stream may queue now. */
    fun streamLimit(): Int = streamLimit.load()

    /** Whether the connection has tightened. */
    fun tight(): Boolean = streamLimit.load() < OUTBOX_CAPACITY

    /** The bytes a stream with [queued] of its own may add now; none when it is not more than zero. */
    fun room(queued: Int): Int {
        val limit = streamLimit.load()
        if (limit >= OUTBOX_CAPACITY) return OUTBOX_CAPACITY - queued
        val own = (if (queued == 0) minOf(limit, NEWCOMER) else limit) - queued
        return maxOf(0, minOf(own, headroom.load()))
    }

    /** Whether a stream with [queued] of its own is worth waking for room. */
    fun roomy(queued: Int): Boolean {
        val limit = streamLimit.load()
        if (limit >= OUTBOX_CAPACITY) return room(queued) >= OUTBOX_LOW_WATER
        val reach = if (queued == 0) minOf(limit, NEWCOMER) else limit
        return room(queued) >= maxOf(1, minOf(OUTBOX_LOW_WATER, reach / 2))
    }

    /** Any thread: [stream] is not worth waking yet and has nothing queued, so nobody else will wake it; the loop does. */
    fun starved(stream: StarvedStream) = line.join(stream)

    // ---- the loop ----

    /** [bytes] more were queued; [fresh] when the stream had none counted before. */
    fun charged(
        bytes: Int,
        fresh: Boolean,
    ) {
        used.addAndFetch(bytes)
        if (fresh) active.addAndFetch(1)
        moved()
    }

    /** quiche took [bytes]; [drained] when the stream has none counted after. Also a closed queue's bytes, by whoever frees it. */
    fun took(
        bytes: Int,
        drained: Boolean,
    ) {
        used.addAndFetch(-bytes)
        if (drained) active.decrementAndFetch()
        moved()
    }

    private fun moved() {
        val now = used.load()
        val held = claim.load()
        if (now - held >= SEND_STEP || held - now >= 2 * SEND_STEP || (now == 0 && held != 0) || tight()) refresh(now)
    }

    /** Claims from the total what the queue holds, in steps, and sets the limits the total's fill leaves this connection. */
    private fun refresh(now: Int) {
        val want = now / SEND_STEP * SEND_STEP
        val held = claim.load()
        if (want != held && claim.compareAndSet(held, want)) total.claim((want - held).toLong())
        val percent = total.percentFull()
        if (percent < TIGHTEN_AT_PERCENT) {
            if (streamLimit.load() < OUTBOX_CAPACITY) {
                streamLimit.store(OUTBOX_CAPACITY)
                line.wakeAll()
            }
            return
        }
        val above = (percent - TIGHTEN_AT_PERCENT).coerceAtMost(100 - TIGHTEN_AT_PERCENT)
        val limit =
            maxOf(
                SEND_MINIMUM.toLong(),
                TIGHT_FROM.toLong() * (100 - TIGHTEN_AT_PERCENT - above) / (100 - TIGHTEN_AT_PERCENT),
            ).toInt()
        val room = maxOf(0, limit - now)
        val share = (limit / (active.load() + 1)).coerceIn(STREAM_LEAST, OUTBOX_CAPACITY)
        headroom.store(room)
        streamLimit.store(share)
        line.wake(room)
    }

    /** The connection ended: what it held goes back to the total. */
    fun close() {
        val held = claim.exchange(0)
        if (held != 0) total.release(held.toLong())
    }
}

/** A stream that waits for its connection to admit it, and that the loop wakes. */
internal interface StarvedStream {
    /** Any thread: the stream looks for room again. */
    fun roomMayBeMade()
}

/**
 * The streams waiting to start: joined by any thread, woken by the loop in the order they joined, each for [NEWCOMER]
 * of the headroom, so a connection that has room for two wakes two, and the rest wait for more. Lock-free.
 */
@Queue
internal class StarvedLine {
    private val head = AtomicReference<Starving>(Starving.Nobody)

    /** The loop's list, reused: the order the line is woken in. */
    private val order = ArrayList<StarvedStream>()

    fun join(stream: StarvedStream) {
        while (true) {
            val now = head.load()
            if (head.compareAndSet(now, Starving.Waits(stream, now))) return
        }
    }

    /** Loop: the connection admits everybody again. */
    fun wakeAll() = wake(WAKE_ALL)

    /** Loop: wakes the ones the [room] pays for, in order; the others stay in line. */
    fun wake(room: Int) {
        if (head.load() === Starving.Nobody) return
        var left = room
        var node = head.exchange(Starving.Nobody)
        while (node is Starving.Waits) {
            order.add(node.stream)
            node = node.next
        }
        var at = order.size - 1
        while (at >= 0 && left >= NEWCOMER) {
            order[at--].roomMayBeMade()
            left -= NEWCOMER
        }
        // Those not woken keep their place: the oldest end up last, so they are woken first.
        while (at >= 0) join(order[at--])
        order.clear()
    }
}

private sealed interface Starving {
    data object Nobody : Starving

    class Waits(
        val stream: StarvedStream,
        val next: Starving,
    ) : Starving
}

/** Room enough for every stream in line. */
private const val WAKE_ALL = 1 shl 30

/** The most a stream with nothing queued may start with while its connection is tightened: its first bytes, then the loop looks. */
internal const val NEWCOMER = 2 * 1024

/** What a stream's share of a tightened connection never falls below, so a stream that is let start can send a little. */
internal const val STREAM_LEAST = 1024

/** What a connection may queue at least, whatever the process holds: the bound nobody else's bytes lower, not a bound a stream. */
internal const val SEND_MINIMUM = 16 * 1024

/** What a connection may queue the moment the total is [TIGHTEN_AT_PERCENT] full. */
internal const val TIGHT_FROM = 4 * 1024 * 1024

/** The fill of the process total from which connections tighten: until then a stream queues what it always did. */
internal const val TIGHTEN_AT_PERCENT = 50
