package com.ditchoom.quic

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.LentDsl
import com.ditchoom.io.chunk.Leases
import kotlin.jvm.JvmInline
import com.ditchoom.outcome.Value

/**
 * What one RFC 9221 datagram receive came to, grouped as a send's is ([DatagramSend]). No outcome is an exception.
 *
 * ```
 * when (val r = datagrams.receive { forEach { handle(readInt()) } }) {
 *     is DatagramReceive.Batch -> Unit                                   // r.count datagrams were handled
 *     DatagramReceive.NotReceived.ReceiverBusy -> Unit                   // another receive of this connection runs
 *     is DatagramReceive.NotReceived.Unavailable -> stop(r)              // NotNegotiated, or ConnectionEnded(end)
 * }
 * ```
 */
sealed interface DatagramReceive<out R> {
    /** [count] datagrams were taken at one resume, every one the connection held then; [value] is what the block made of them. */
    @Value
    class Batch<out R>(
        val value: R,
        val count: Int,
    ) : DatagramReceive<R> {
        override fun toString(): String = "Batch($count, $value)"
    }

    /** No datagram was received. */
    sealed interface NotReceived : DatagramReceive<Nothing> {
        /** Another receive of this connection is under way: its datagrams have one receiver at a time. */
        data object ReceiverBusy : NotReceived

        /** No datagram will arrive: stop receiving. */
        sealed interface Unavailable : NotReceived {
            /** Datagrams are off on this endpoint, or the peer did not advertise them. */
            data object NotNegotiated : Unavailable

            /** The connection ended with [end], and every datagram it had received before was taken. */
            @Value
            class ConnectionEnded(
                val end: QuicConnectionEnd,
            ) : Unavailable
        }
    }
}

/**
 * The datagrams one receive took, oldest first, as the connection's raw memory: read in place and reused by the next receive,
 * and nothing guards a use after the receive's block. The public view is [LentBatch], which lends each datagram guarded.
 */
@InternalQuicApi
interface QuicDatagramBatch {
    /** How many datagrams the batch holds; at least one. */
    val size: Int

    /** The datagram at [index], from its first byte to its last; throws [IndexOutOfBoundsException] outside `0 until size`. */
    operator fun get(index: Int): ReadBuffer
}

/** [action] on each datagram of the batch, oldest first. */
@InternalQuicApi
inline fun QuicDatagramBatch.forEach(action: (ReadBuffer) -> Unit) {
    for (index in 0 until size) action(get(index))
}

/**
 * The datagrams one [QuicDatagrams.receive] took, valid only inside its block (the batch is lent too). Each datagram is a
 * [Lent], generation-stamped: it is valid only inside the block that [forEach] or [at] runs on it, and a use after, a later
 * datagram's included, throws [com.ditchoom.io.LentAfterScope]. [Lent.copy] what must outlive it. A value class over the raw
 * batch: lending allocates nothing.
 */
@LentDsl
@JvmInline
@OptIn(InternalQuicApi::class)
value class LentBatch
    @InternalQuicApi
    constructor(
        @PublishedApi internal val raw: QuicDatagramBatch,
    ) {
        /** How many datagrams the batch holds; at least one. */
        val size: Int get() = raw.size

        /** [each] on every datagram, oldest first, each lent for its own call. */
        @OptIn(InternalIoApi::class)
        inline fun forEach(each: Lent.() -> Unit) {
            val stripe = Leases.stripe()
            for (index in 0 until raw.size) {
                val lease = Leases.lend(raw[index], stripe)
                try {
                    Lent(lease).each()
                } finally {
                    Leases.end(lease)
                }
            }
        }

        /** [each] on the datagram at [index], lent for the call; throws [IndexOutOfBoundsException] outside `0 until size`. */
        @OptIn(InternalIoApi::class)
        inline fun <R> at(
            index: Int,
            each: Lent.() -> R,
        ): R {
            val lease = Leases.lend(raw[index], Leases.stripe())
            try {
                return Lent(lease).each()
            } finally {
                Leases.end(lease)
            }
        }
    }
