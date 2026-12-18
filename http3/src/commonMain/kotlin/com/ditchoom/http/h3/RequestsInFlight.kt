@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3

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
            live.addAndFetch(1)
            return slot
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

    /** What the requests still in flight left, by stream id: [Http3RequestUnfinished.NotSent] while nothing of one went out. */
    fun owed(): List<Http3RequestUnfinished> {
        lock()
        try {
            val owed = ArrayList<Http3RequestUnfinished>(live.load())
            for (slot in 0 until high) {
                val stream = streams[slot]?.streamId ?: continue
                owed.add(if (sent[slot]) Http3RequestUnfinished.SentNoAck(stream) else Http3RequestUnfinished.NotSent(stream))
            }
            owed.sortBy { it.streamId.id }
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
    }
}
