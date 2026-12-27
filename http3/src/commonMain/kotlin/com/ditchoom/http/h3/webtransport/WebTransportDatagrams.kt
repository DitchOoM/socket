@file:OptIn(ExperimentalAtomicApi::class, ExperimentalIoApi::class, InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.VarIntCodec
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.outcome.Handle
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.InternalQuicApi
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

// A WebTransport session's datagrams (draft-ietf-webtrans-http3-17 §4.5): sent behind the session's Quarter Stream ID,
// received into the session's slot ring and read with `receive`.

/**
 * A session's datagram: its Quarter Stream ID, then [inner]'s encoding of the value, read and never moved. It states no
 * size, which would box one per send: the core finds a value too large for a datagram as it encodes it.
 */
internal class SessionPrefixed<T>(
    private val quarterId: Long,
    /** The value's own encoder. */
    val inner: Encoder<T>,
) : Encoder<T> {
    /** The bytes of the Quarter Stream ID in front of every value. */
    val prefixBytes: Int = VarIntCodec.encodedLength(quarterId)

    override fun encode(
        buffer: WriteBuffer,
        value: T,
        context: EncodeContext,
    ) {
        VarIntCodec.encode(buffer, quarterId, context)
        inner.encode(buffer, value, context)
    }
}

/** Whether the session's datagram flow was closed by its owner; the session itself goes on. */
private sealed interface Flow {
    data object Open : Flow

    data object Closed : Flow
}

/** What one look at a queued session's ring found. */
private enum class RingLook { Delivered, Empty, Ended }

/** What became of a datagram routed to a session. */
internal enum class DatagramHandoff {
    /** Queued for the session's reader (the ring counts what it drops for want of room). */
    Delivered,

    /** Dropped: the session cannot take it now. */
    Dropped,
}

/**
 * One session's datagrams, on its connection's one datagram channel: the same [Datagrams.OnePeer] every transport shares, with
 * the session's Quarter Stream ID in front of every payload. What arrives is copied into the session's slot ring and read with
 * [receiveStep] (`receive`, `receiveEach`), one reader at a time: a datagram costs a copy and no allocation.
 *
 * A send never waits: it answers [DatagramSend.Sent], or [DatagramSend.Dropped] with the connection's reason (`Full`: the
 * connection's send queue; `TooBig`: past [maxPayload]; `Closed`: the session ended,
 * was refused, or this flow was closed). [close] ends the session's datagram flow only: the session and its streams go on.
 */
@Handle
internal class SessionDatagrams(
    private val core: WebTransportSessionCore,
    private val carried: LinkDatagrams.Negotiated,
    factory: BufferFactory,
    bound: DatagramQueueBound,
) : Datagrams.OnePeer {
    /** The session's id on the wire: the CONNECT stream's id. */
    val sessionId: Long get() = core.id.id

    private val prefixed = SessionPrefixed(core.id.id / 4, Bytes)
    private val flow = AtomicReference<Flow>(Flow.Open)
    private val ring = SessionDatagramRing(bound, factory)
    private val receiving = AtomicInt(FREE)
    private val lender = DatagramLender()

    /** Datagrams dropped, oldest first, because the ring was full. */
    val dropped: Long get() = ring.dropped

    override val peer: SocketAddress get() = carried.endpoint.peer

    override val delivery: DatagramDelivery get() = DatagramDelivery.Deduplicated

    /** The connection's largest datagram less the session's id in front of it; as the connection's datagrams say. */
    override val maxPayload: ByteCount
        get() {
            val room = carried.endpoint.maxPayload
            val prefix = prefixed.prefixBytes.bytes
            return if (room > prefix) room - prefix else ByteCount.ZERO
        }

    override val isOpen: Boolean get() = !flowClosed() && takes()

    /** Whether the session can carry a datagram: a pending one can, a refused or ended one cannot. */
    private fun takes(): Boolean =
        when (core.state()) {
            SessionState.Pending, SessionState.Open, SessionState.Draining -> true
            SessionState.NotEstablished, is SessionState.Ended -> false
        }

    override fun send(payload: ReadBuffer): DatagramSend =
        if (isOpen) carried.sendDatagram(payload, prefixed) else DatagramSend.Dropped.Closed

    override fun close() {
        flow.store(Flow.Closed)
        ended()
    }

    /** Whether the owner closed this flow, for the receive that finds the ring closed. */
    private fun flowClosed(): Boolean =
        when (flow.load()) {
            Flow.Closed -> true
            Flow.Open -> false
        }

    /** The session ended, or its flow was closed: nothing will be delivered, and what was held is released. */
    fun ended() = ring.close()

    @InternalIoApi
    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        // A datagram already queued is lent without suspending, so without making a continuation.
        if (pollOne(handler)) return ReceiveStep.Delivered
        return awaitOne(handler)
    }

    private fun pollOne(handler: DatagramHandler): Boolean {
        if (!receiving.compareAndSet(FREE, TAKEN)) return false
        try {
            return ring.take({ lend(it, handler) }, { false }, { false })
        } finally {
            receiving.store(FREE)
        }
    }

    private suspend fun awaitOne(handler: DatagramHandler): ReceiveStep {
        if (!receiving.compareAndSet(FREE, TAKEN)) return ReceiveStep.Overlapped
        try {
            while (true) {
                val look = ring.take({ lendLook(it, handler) }, { RingLook.Empty }, { RingLook.Ended })
                when (look) {
                    RingLook.Delivered -> return ReceiveStep.Delivered
                    RingLook.Ended -> return closedReceipt()
                    RingLook.Empty -> ring.awaitArrival()
                }
            }
        } finally {
            receiving.store(FREE)
        }
    }

    private fun lend(
        datagram: ReadBuffer,
        handler: DatagramHandler,
    ): Boolean {
        lender.lend(datagram, peer, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
        return true
    }

    private fun lendLook(
        datagram: ReadBuffer,
        handler: DatagramHandler,
    ): RingLook {
        lend(datagram, handler)
        return RingLook.Delivered
    }

    private suspend fun closedReceipt(): DatagramReceipt.Closed =
        if (flowClosed()) DatagramReceipt.Closed() else DatagramReceipt.Closed(core.awaitEnd())

    /** Takes a datagram [lent] (its payload from its position on) for this session. */
    fun deliver(lent: ReadBuffer): DatagramHandoff {
        if (!takes()) return DatagramHandoff.Dropped
        return when (ring.offer(lent)) {
            RingOffer.Queued, RingOffer.DroppedNewest -> DatagramHandoff.Delivered
            RingOffer.Closed -> DatagramHandoff.Dropped
        }
    }

    private companion object {
        const val FREE = 0
        const val TAKEN = 1
    }
}
