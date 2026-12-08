@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.conn

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.quic.core.observe.Queue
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
 * end, oldest first, for the receives after it. At most the connection's receive queue bound of them, each in memory of
 * its own. Each goes to one taker: [next] moves past it by compare-and-set, a taker owns what it took and frees it, and
 * [freeAll] moves past every one left and frees those. Built once inside at the end; any thread takes.
 */
@Queue
internal class HeldDatagrams(
    private val buffers: List<PlatformBuffer>,
    private val lengths: IntArray,
) {
    /** The oldest datagram not taken yet; [buffers].size once every one was taken or freed. */
    private val next = AtomicInt(0)

    /** How many are left to take. */
    fun left(): Int = (buffers.size - next.load()).coerceAtLeast(0)

    /** The oldest datagram left, the caller's from here on. */
    fun takeOne(): HeldDatagram {
        while (true) {
            val at = next.load()
            if (at >= buffers.size) return HeldDatagram.NoneLeft
            if (next.compareAndSet(at, at + 1)) return HeldDatagram.Taken(shaped(at))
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
        while (true) {
            val at = next.load()
            val count = minOf(most, buffers.size - at)
            if (count <= 0) return 0
            if (next.compareAndSet(at, at + count)) {
                for (index in at until at + count) take(shaped(index), lengths[index])
                return count
            }
        }
    }

    /** Frees every datagram no receive took; a receive after this takes none. */
    fun freeAll() {
        val from = next.exchange(buffers.size)
        for (index in from until buffers.size) buffers[index].freeNativeMemory()
    }

    private fun shaped(index: Int): PlatformBuffer =
        buffers[index].apply {
            position(0)
            setLimit(lengths[index])
        }

    companion object {
        /** None held: datagrams were off, none was waiting, or the connection's handshake never completed. */
        val None = HeldDatagrams(emptyList(), IntArray(0))
    }
}
