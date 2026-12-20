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
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.VarIntCodec
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramCloseReason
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
import com.ditchoom.quic.InternalQuicApi
import kotlin.concurrent.atomics.AtomicInt
import com.ditchoom.io.Lent
import com.ditchoom.io.chunk.Leases
import com.ditchoom.quic.Bytes
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

// A WebTransport session's datagrams (draft-ietf-webtrans-http3-17 §4.5): sent behind the session's Quarter Stream ID,
// received either queued (copied into the session's slot ring, read with `receive`) or lent to a callback (no copy, no
// suspension).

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
    /** Queued for the session's reader (the ring counts what it drops for want of room), or handed to its receiver. */
    Delivered,

    /** Dropped: the session cannot take it now. */
    Dropped,
}

/**
 * One session's datagrams, on its connection's one datagram channel: the same [Datagrams.OnePeer] every transport shares, with
 * the session's Quarter Stream ID in front of every payload. Sends are common to both kinds; a session receives either [Queued]
 * (copied into its slot ring, [receiveStep] suspends) or [Direct] (the lent bytes, valid only inside the callback, so the
 * endpoint only sends and a receive answers [DatagramReceipt.Closed] at once).
 *
 * A send never waits: it answers [DatagramSend.Sent], or [DatagramSend.Dropped] with the connection's reason (`Full`: the
 * connection's send queue; `TooBig`: past [maxPayload], also when the connection carries no datagrams; `Closed`: the session ended,
 * was refused, or this flow was closed). [close] ends the session's datagram flow only: the session and its streams go on.
 */
sealed class SessionDatagrams(
    internal val core: WebTransportSessionCore,
    private val link: QuicLink,
) : Datagrams.OnePeer {
    /** The session's id on the wire: the CONNECT stream's id. */
    val sessionId: Long get() = core.id.id

    private val quarterId = core.id.id / 4
    private val prefixedBytes = SessionPrefixed(quarterId, Bytes)
    private val flow = AtomicReference<Flow>(Flow.Open)

    // The last value encoder's prefixed form, so a session that sends with one encoder makes it once; stateless, so shared.
    private val prefixedValue = AtomicReference<SessionPrefixed<*>>(prefixedBytes)

    override val peer: SocketAddress get() = link.connection.datagrams.peer

    override val delivery: DatagramDelivery get() = DatagramDelivery.Deduplicated

    /** The connection's largest datagram less the session's id in front of it; zero while the connection carries none. */
    override val maxPayload: ByteCount
        get() {
            val room = link.connection.datagrams.maxPayload
            val prefix = prefixedBytes.prefixBytes.bytes
            return if (room > prefix) room - prefix else ByteCount.ZERO
        }

    override val isOpen: Boolean
        get() =
            when (flow.load()) {
                Flow.Closed -> false
                Flow.Open ->
                    when (core.state()) {
                        SessionState.Pending, SessionState.Open, is SessionState.Draining -> true
                        SessionState.NotEstablished, is SessionState.Ended -> false
                    }
            }

    override fun send(payload: ReadBuffer): DatagramSend = sent(payload, prefixedBytes)

    /** Queues [value], encoded by [encoder] behind the session's id straight into the core's send queue, never suspending. */
    fun <T> send(
        value: T,
        encoder: Encoder<T>,
    ): DatagramSend = sent(value, prefixedWith(encoder))

    /** Queues the lent bytes of a datagram receive as one datagram of this session, in place: an echo is `receiveEach { send(it.unguarded()) }`. */
    fun send(lent: Lent): DatagramSend = send(lent.unguarded())

    override fun close() {
        flow.store(Flow.Closed)
        ended()
    }

    private fun <T> prefixedWith(encoder: Encoder<T>): SessionPrefixed<T> {
        val last = prefixedValue.load()
        // The same encoder object encodes the same type.
        @Suppress("UNCHECKED_CAST")
        if (last.inner === encoder) return last as SessionPrefixed<T>
        return SessionPrefixed(quarterId, encoder).also { prefixedValue.store(it) }
    }

    private fun <T> sent(
        value: T,
        prefixed: SessionPrefixed<T>,
    ): DatagramSend {
        when (flow.load()) {
            Flow.Closed -> return DatagramSend.Dropped.Closed
            Flow.Open -> Unit
        }
        when (core.state()) {
            is SessionState.Ended, SessionState.NotEstablished -> return DatagramSend.Dropped.Closed
            SessionState.Pending, SessionState.Open, is SessionState.Draining -> Unit
        }
        return link.sendDatagram(value, prefixed)
    }

    /** Whether the owner closed this flow, for the receive that finds the ring closed. */
    internal fun flowClosed(): Boolean =
        when (flow.load()) {
            Flow.Closed -> true
            Flow.Open -> false
        }

    /** Takes a datagram [lent] (its payload from its position on) for this session. */
    internal abstract fun deliver(lent: ReadBuffer): DatagramHandoff

    /** The session ended, or its flow was closed: nothing will be delivered, and what was held is released. */
    internal abstract fun ended()

    /**
     * A session whose datagrams are copied into its slot ring and read with [receiveStep] (`receive`, `receiveEach`), one reader at
     * a time: a datagram costs a copy and no allocation.
     */
    class Queued internal constructor(
        sessionCore: WebTransportSessionCore,
        quicLink: QuicLink,
        factory: BufferFactory,
        bound: DatagramQueueBound,
    ) : SessionDatagrams(sessionCore, quicLink) {
        private val ring = SessionDatagramRing(bound, factory)
        private val receiving = AtomicInt(FREE)
        private val lender = DatagramLender()

        /** Datagrams dropped, oldest first, because the ring was full. */
        val dropped: Long get() = ring.dropped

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

        override fun deliver(lent: ReadBuffer): DatagramHandoff {
            when (core.state()) {
                SessionState.Pending, SessionState.Open, is SessionState.Draining -> Unit
                SessionState.NotEstablished, is SessionState.Ended -> return DatagramHandoff.Dropped
            }
            return when (ring.offer(lent)) {
                RingOffer.Queued, RingOffer.DroppedNewest -> DatagramHandoff.Delivered
                RingOffer.Closed -> DatagramHandoff.Dropped
            }
        }

        override fun ended() = ring.close()

        private companion object {
            const val FREE = 0
            const val TAKEN = 1
        }
    }

    /** A session whose datagrams are lent to [receiver] on the connection's reader: it must not suspend or keep the bytes. */
    class Direct internal constructor(
        sessionCore: WebTransportSessionCore,
        quicLink: QuicLink,
        private val receiver: WebTransportDatagramReceiver,
    ) : SessionDatagrams(sessionCore, quicLink) {
        /** The datagrams go to the receiver as they arrive, so there is nothing to wait for: the receive is over at once. */
        @InternalIoApi
        override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = DatagramReceipt.Closed()

        override fun deliver(lent: ReadBuffer): DatagramHandoff {
            when (core.state()) {
                // Nothing buffers for a receiver: the draft lets a datagram before the 2xx be dropped.
                SessionState.Pending, SessionState.NotEstablished, is SessionState.Ended -> return DatagramHandoff.Dropped
                SessionState.Open, is SessionState.Draining -> Unit
            }
            if (flowClosed()) return DatagramHandoff.Dropped
            try {
                lend(lent)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (thrown: Throwable) {
                // A receiver that throws ends its own session only; the connection's other sessions keep their datagrams.
                core.settle(WebTransportSessionEnd.AbortedByLocal(WebTransportAbort.HandlerFailed(thrown)))
            }
            return DatagramHandoff.Delivered
        }

        override fun ended() = Unit

        // The datagram is the receiver's `this` for its call only: the lease ends with it, so a kept reference throws.
        private fun lend(bytes: ReadBuffer) {
            val lease = Leases.lend(bytes, Leases.stripe())
            try {
                with(receiver) { Lent(lease).onDatagram() }
            } finally {
                Leases.end(lease)
            }
        }
    }
}
