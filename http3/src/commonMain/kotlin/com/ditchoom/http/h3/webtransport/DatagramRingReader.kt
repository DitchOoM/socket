@file:OptIn(ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What one look at the ring found. */
private enum class RingLook { Delivered, Empty, Ended }

/** Reads a [SessionDatagramRing] a datagram a step, one receive at a time: what a `receiveStep` over a ring is made of. Allocates nothing per datagram. */
internal class DatagramRingReader(
    private val ring: SessionDatagramRing,
) {
    private val receiving = AtomicInt(FREE)
    private val lender = DatagramLender()

    /** What the endpoint over the ring says of itself. */
    interface Ends {
        /** Why there is no datagram any more, once the ring is closed. */
        suspend fun closed(): DatagramReceipt.Closed
    }

    /** Lends the oldest queued datagram to [handler], if there is one and nobody else receives. */
    fun pollOne(handler: DatagramHandler): Boolean {
        if (!receiving.compareAndSet(FREE, TAKEN)) return false
        try {
            return ring.take({ datagram, from -> lend(datagram, from, handler) }, { false }, { false })
        } finally {
            receiving.store(FREE)
        }
    }

    /** [pollOne], which waits for a datagram or the ring's end. */
    suspend fun awaitOne(
        ends: Ends,
        handler: DatagramHandler,
    ): ReceiveStep {
        if (!receiving.compareAndSet(FREE, TAKEN)) return ReceiveStep.Overlapped
        try {
            while (true) {
                val look = ring.take({ datagram, from -> lendLook(datagram, from, handler) }, { RingLook.Empty }, { RingLook.Ended })
                when (look) {
                    RingLook.Delivered -> return ReceiveStep.Delivered
                    RingLook.Ended -> return ends.closed()
                    RingLook.Empty -> ring.awaitArrival()
                }
            }
        } finally {
            receiving.store(FREE)
        }
    }

    private fun lend(
        datagram: ReadBuffer,
        from: SocketAddress,
        handler: DatagramHandler,
    ): Boolean {
        lender.lend(datagram, from, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
        return true
    }

    private fun lendLook(
        datagram: ReadBuffer,
        from: SocketAddress,
        handler: DatagramHandler,
    ): RingLook {
        lend(datagram, from, handler)
        return RingLook.Delivered
    }

    private companion object {
        const val FREE = 0
        const val TAKEN = 1
    }
}
