@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.keptMemory
import com.ditchoom.io.loop.Queue
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What a receive after the end took of the held datagrams: the oldest left, or none is left. */
internal sealed interface HeldDatagram {
    /** A datagram, from its first byte to its last, in [buffer], which is the taker's from here on. */
    class Taken(
        val buffer: PlatformBuffer,
    ) : HeldDatagram

    data object NoneLeft : HeldDatagram
}

/**
 * The RFC 9221 datagrams a connection had received and no receive had taken when it ended, read out of quiche at the
 * end, oldest first, for the receives after it. At most the connection's receive queue bound of them, each [Rested], so
 * nobody has to give them back. Each goes to one taker: [next] moves past it by compare-and-set, and the taker gets it in
 * memory of [factory], its to free. [freeAll] moves past every one left. Built once inside at the end; any thread takes.
 */
@Queue
internal class HeldDatagrams(
    private val waiting: List<Rested>,
    private val factory: BufferFactory,
) {
    /** The oldest datagram not taken yet; [waiting].size once every one was taken or let go. */
    private val next = AtomicInt(0)

    /** How many are left to take. */
    fun left(): Int = (waiting.size - next.load()).coerceAtLeast(0)

    /** The bytes of those left to take. */
    fun bytesLeft(): Long {
        var total = 0L
        for (index in next.load() until waiting.size) total += waiting[index].remaining
        return total
    }

    /** The oldest datagram left, the caller's from here on. */
    fun takeOne(): HeldDatagram {
        while (true) {
            val at = next.load()
            if (at >= waiting.size) return HeldDatagram.NoneLeft
            if (next.compareAndSet(at, at + 1)) return HeldDatagram.Taken(waiting[at].let { it.lend(it.remaining, factory) })
        }
    }

    /**
     * The oldest datagrams left, [most] at most, each handed to [take] with its length, oldest first; how many. They
     * are the caller's from here on, to free once it is done with them.
     */
    fun takeUpTo(
        most: Int,
        take: (PlatformBuffer, Int) -> Unit,
    ): Int {
        for (count in 0 until most) {
            when (val one = takeOne()) {
                is HeldDatagram.Taken -> take(one.buffer, one.buffer.limit())
                is HeldDatagram.NoneLeft -> return count
            }
        }
        return most
    }

    /** The caller is done with them: a receive after this takes none. */
    fun freeAll() = next.store(waiting.size)

    companion object {
        /** None held: datagrams were off, none was waiting, or the connection's handshake never completed. */
        val None = HeldDatagrams(emptyList(), keptMemory())
    }
}
