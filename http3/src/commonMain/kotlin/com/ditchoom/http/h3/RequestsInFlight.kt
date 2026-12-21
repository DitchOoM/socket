@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3

import com.ditchoom.http.BodySent
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.quic.StreamPriority
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The requests one HTTP/3 connection has in flight, kept in primitive arrays: a request takes a slot when it starts and frees
 * it when it ends, with no object made per request. What a graceful end waits on ([awaitNone]), and what an end that did
 * not wait leaves behind ([owed]). Every call is a few array writes under a spin guard, so none of them suspends.
 *
 * Once [refuseNew] is called no request enters: the connection is going away and a new request would only keep it open.
 */
internal class RequestsInFlight {
    private val guard = AtomicInt(0)
    private var streams = arrayOfNulls<H3Stream>(INITIAL)
    private var sent = BooleanArray(INITIAL)

    // The priority a client's PRIORITY_UPDATE gave the request in each slot, packed (see [PriorityField.pack]), or [NO_UPDATE].
    private var updated = IntArray(INITIAL)

    // PRIORITY_UPDATEs that named a request stream that had not arrived yet (RFC 9218 §7.1), oldest overwritten first.
    private val waitingIds = LongArray(WAITING)
    private val waitingPriorities = IntArray(WAITING)
    private var waitingCount = 0
    private var freeSlots = IntArray(INITIAL)
    private var freeTop = 0
    private var high = 0
    private val live = AtomicInt(0)
    private val closed = AtomicInt(0)
    private val waiter = AtomicReference<CompletableDeferred<Unit>?>(null)

    /** How many requests are in flight now. */
    val count: Int get() = live.load()

    /** Whether a request may still start. */
    val accepting: Boolean get() = closed.load() == 0

    /** From now on no request enters: [enter] answers [REFUSED]. */
    fun refuseNew() = closed.store(1)

    /** The slot of a request on [stream] that starts now, with no byte of it sent; [REFUSED] when no request may start. */
    fun enter(stream: H3Stream): Int {
        lock()
        try {
            if (closed.load() != 0) return REFUSED
            val slot =
                if (freeTop > 0) {
                    freeSlots[--freeTop]
                } else {
                    if (high == streams.size) grow()
                    high++
                }
            streams[slot] = stream
            sent[slot] = false
            updated[slot] = NO_UPDATE
            live.addAndFetch(1)
            return slot
        } finally {
            unlock()
        }
    }

    /**
     * A client's PRIORITY_UPDATE says request stream [streamId] now has [priority] (RFC 9218 §7.2: it replaces what the
     * request's Priority header said). Applied to the stream when its request is in flight; kept, bounded, for a request whose
     * stream has not arrived yet (§7.1 lets a server drop the oldest when it must).
     */
    fun update(
        streamId: Long,
        priority: StreamPriority,
    ) {
        val packed = PriorityField.pack(priority)
        lock()
        try {
            for (slot in 0 until high) {
                val stream = streams[slot] ?: continue
                if (stream.streamId.id != streamId) continue
                updated[slot] = packed
                stream.reprioritize(priority)
                return
            }
            for (i in 0 until waitingCount) {
                if (waitingIds[i] == streamId) {
                    waitingPriorities[i] = packed
                    return
                }
            }
            if (waitingCount == WAITING) {
                waitingIds.copyInto(waitingIds, 0, 1, WAITING)
                waitingPriorities.copyInto(waitingPriorities, 0, 1, WAITING)
                waitingCount--
            }
            waitingIds[waitingCount] = streamId
            waitingPriorities[waitingCount] = packed
            waitingCount++
        } finally {
            unlock()
        }
    }

    /**
     * The request in [slot] has its Priority header read: its stream is scheduled by [header], unless a PRIORITY_UPDATE already
     * named a newer priority, which wins (RFC 9218 §7.2), or one waited for this stream, which is applied now.
     */
    fun settle(
        slot: Int,
        header: StreamPriority,
    ) {
        lock()
        try {
            val stream = streams[slot] ?: return
            if (updated[slot] != NO_UPDATE) return
            var priority = header
            for (i in 0 until waitingCount) {
                if (waitingIds[i] != stream.streamId.id) continue
                priority = PriorityField.unpack(waitingPriorities[i])
                updated[slot] = waitingPriorities[i]
                waitingIds.copyInto(waitingIds, i, i + 1, waitingCount)
                waitingPriorities.copyInto(waitingPriorities, i, i + 1, waitingCount)
                waitingCount--
                break
            }
            stream.reprioritize(priority)
        } finally {
            unlock()
        }
    }

    /** The request in [slot] has started to reach the peer: if it ends now, the peer may have it. */
    fun markSent(slot: Int) {
        lock()
        try {
            if (streams[slot] != null) sent[slot] = true
        } finally {
            unlock()
        }
    }

    /** The request in [slot] ended. */
    fun leave(slot: Int) {
        var none = false
        lock()
        try {
            if (streams[slot] == null) return
            streams[slot] = null
            if (freeTop == freeSlots.size) freeSlots = freeSlots.copyOf(freeSlots.size * 2)
            freeSlots[freeTop++] = slot
            none = live.addAndFetch(-1) == 0
        } finally {
            unlock()
        }
        if (none) waiter.load()?.complete(Unit)
    }

    /** Suspends until no request is in flight; returns at once when none is. Gives way to cancellation. */
    suspend fun awaitNone() {
        if (live.load() == 0) return
        val parked = waiter.load() ?: CompletableDeferred<Unit>().also { made -> if (!waiter.compareAndSet(null, made)) return awaitNone() }
        // The last request may have left between the count and the waiter being there.
        if (live.load() == 0) parked.complete(Unit)
        parked.await()
    }

    /** What the requests still in flight left, by stream id: [RequestUnfinished.NotSent] while nothing of one went out. */
    fun owed(): List<RequestUnfinished> {
        lock()
        try {
            val owed = ArrayList<RequestUnfinished>(live.load())
            for (slot in 0 until high) {
                val stream = streams[slot]?.streamId ?: continue
                owed.add(
                    if (sent[slot]) RequestUnfinished.SentNoAck(stream.id, BodySent.Uncounted) else RequestUnfinished.NotSent(stream.id),
                )
            }
            owed.sortBy { it.id }
            return owed
        } finally {
            unlock()
        }
    }

    /** Cuts every request still in flight with [code], as a block's end cuts what it left open, and frees their slots. */
    suspend fun cutAll(
        code: Long,
        why: ResetWhy,
    ) {
        val open = ArrayList<H3Stream>(live.load())
        lock()
        try {
            for (slot in 0 until high) streams[slot]?.let { open.add(it) }
        } finally {
            unlock()
        }
        for (stream in open) {
            stream.resetQuietly(code, why)
            stream.leaveFlight()
        }
    }

    private fun grow() {
        val size = streams.size * 2
        streams = streams.copyOf(size)
        sent = sent.copyOf(size)
        updated = updated.copyOf(size)
    }

    private fun lock() {
        while (!guard.compareAndSet(0, 1)) {
            // A holder is a few array writes away from leaving.
        }
    }

    private fun unlock() = guard.store(0)

    companion object {
        /** [enter]'s answer when no request may start. */
        const val REFUSED: Int = -1

        private const val INITIAL = 8
        private const val NO_UPDATE = -1
        private const val WAITING = 16
    }
}
