@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.http3

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.freeIfNeeded
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** How many datagrams one session holds, unread, before the oldest is dropped. At least 1. */
internal class DatagramQueueBound private constructor(
    val datagrams: Int,
) {
    override fun toString(): String = "DatagramQueueBound($datagrams)"

    companion object {
        /** What a session holds when its caller chose no bound. */
        val Default: DatagramQueueBound = DatagramQueueBound(64)

        /** A bound of [datagrams], or why there is none. */
        fun of(datagrams: Int): DatagramQueueBoundOf =
            if (datagrams < 1) DatagramQueueBoundOf.NotPositive(datagrams) else DatagramQueueBoundOf.Made(DatagramQueueBound(datagrams))
    }
}

/** What [DatagramQueueBound.of] made. */
internal sealed interface DatagramQueueBoundOf {
    /** The bound, [bound]. */
    class Made(
        val bound: DatagramQueueBound,
    ) : DatagramQueueBoundOf

    /** [asked] was under 1. */
    class NotPositive(
        val asked: Int,
    ) : DatagramQueueBoundOf
}

/** One datagram's payload, copied into pooled memory the reader owns until it [release]s it; releasing twice frees once. */
internal class DatagramCopy(
    /** The payload, positioned to read. */
    val bytes: PlatformBuffer,
) {
    private val released = AtomicInt(0)

    /** Whether [release] has run. */
    val isReleased: Boolean get() = released.load() == 1

    /** Gives the memory back, once; a later call does nothing. */
    fun release() {
        if (released.compareAndSet(0, 1)) bytes.freeIfNeeded()
    }
}

/** What [DatagramInbox.offer] did with a copy. */
internal enum class InboxOffer {
    /** The copy is queued: the reader, or the drop of an older one, releases it. */
    Queued,

    /** The inbox is closed: the copy was released. */
    Closed,
}

/** What taking from a [DatagramInbox] without waiting answered. */
internal sealed interface Taken {
    /** The oldest copy, [copy]: the taker releases it. */
    class Datagram(
        val copy: DatagramCopy,
    ) : Taken

    /** Nothing is queued. */
    data object Empty : Taken

    /** The inbox is closed and holds nothing. */
    data object Closed : Taken
}

/**
 * A session's bounded queue of copied datagrams, lock-free (a buffered channel that drops its oldest). Full, an offer
 * drops the oldest and counts it in [dropped]: a stale datagram matters less than a fresh one, and the sender can
 * never block the connection's one reader. [close] releases everything queued and refuses every later offer, so no copy
 * is left behind by a session that ends while the demux routes to it.
 */
internal class DatagramInbox(
    bound: DatagramQueueBound,
) {
    private val closed = AtomicInt(0)
    private val drops = AtomicLong(0)
    private val queue =
        Channel<DatagramCopy>(bound.datagrams, BufferOverflow.DROP_OLDEST) { copy ->
            // Counted only while open: what close() releases is the session ending, not the queue overflowing.
            if (closed.load() == 0) drops.addAndFetch(1L)
            copy.release()
        }

    /** How many datagrams were dropped for want of room while the session was open. */
    val dropped: Long get() = drops.load()

    /** Queues [copy], dropping the oldest if the queue is full; releases it if the inbox is closed. */
    fun offer(copy: DatagramCopy): InboxOffer {
        if (queue.trySend(copy).isSuccess) return InboxOffer.Queued
        copy.release()
        return InboxOffer.Closed
    }

    /** Takes the oldest copy without waiting. */
    fun take(): Taken {
        val result = queue.tryReceive()
        return when {
            result.isSuccess -> Taken.Datagram(result.getOrThrow())
            result.isClosed -> Taken.Closed
            else -> Taken.Empty
        }
    }

    /** Suspends until a copy is queued, or the inbox is closed; the taker releases the copy. */
    suspend fun await(): Taken {
        val result = queue.receiveCatching()
        return if (result.isSuccess) Taken.Datagram(result.getOrThrow()) else Taken.Closed
    }

    /** Releases every queued copy and refuses later offers. */
    fun close() {
        closed.store(1)
        queue.cancel()
    }
}
