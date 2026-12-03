@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.http3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.socket.http3.codec.VarIntCodec
import com.ditchoom.socket.quic.Bytes
import com.ditchoom.socket.quic.DatagramSend
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

// A WebTransport session's datagrams (draft-ietf-webtrans-http3-17 §4.5): sent behind the session's Quarter Stream ID,
// received either queued (a copy per datagram, read with `receive`) or lent to a callback (no copy, no suspension).

/**
 * The largest payload one datagram carries, as this session last learned it. The core has no accessor for it, because it
 * moves with the path MTU: it is learned from a refusal ([WebTransportDatagramSend.TooLarge]).
 */
internal sealed interface MaxPayload {
    /** No send has been refused for size yet, so the limit has not been seen. */
    data object Unknown : MaxPayload

    /** The last refusal said [bytes] fit. It can have moved since; the core's answer to the next send is the authority. */
    data class Known(
        val bytes: Int,
    ) : MaxPayload
}

/** What one send of a session's datagram came to. None is an exception. */
internal sealed interface WebTransportDatagramSend {
    /** Queued to be sent; a datagram is never retransmitted. */
    data object Sent : WebTransportDatagramSend

    /** Nothing was queued. */
    sealed interface NotSent : WebTransportDatagramSend

    /** The connection's send queue is full: wait with [awaitRoom] and send again, or drop. */
    class QueueFull(
        private val full: DatagramSend.NotSent.QueueFull,
    ) : NotSent {
        /** Suspends until the queue has room again. */
        suspend fun awaitRoom() = full.awaitRoom()
    }

    /** The payload does not fit: [maxBytes] is the most one datagram of this session carries now, after its id. */
    data class TooLarge(
        val maxBytes: Int,
    ) : NotSent

    /** The session is over, as [end] says. */
    data class SessionEnded(
        val end: WebTransportSessionEnd,
    ) : NotSent

    /** The session's CONNECT was refused: it never was. */
    data object SessionNotEstablished : NotSent

    /** The connection carries no datagram any more, or never did. */
    data class ConnectionUnavailable(
        val why: DatagramSend.NotSent.Unavailable,
    ) : NotSent
}

/** A session's datagram: its Quarter Stream ID, then a payload's remaining bytes, read and never moved. */
internal class SessionPrefixed(
    private val quarterId: Long,
) : Encoder<ReadBuffer> {
    /** The bytes of the Quarter Stream ID in front of every payload. */
    val prefixBytes: Int = VarIntCodec.encodedLength(quarterId)

    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) {
        VarIntCodec.encode(buffer, quarterId, context)
        Bytes.encode(buffer, value, context)
    }

    override fun wireSize(
        value: ReadBuffer,
        context: EncodeContext,
    ): WireSize = WireSize.Exact(prefixBytes + value.remaining())
}

/** What a queued session's [SessionDatagrams.Queued.receive] answered. */
internal sealed interface WebTransportDatagramReceive<out R> {
    /** One datagram's payload was read; [value] is what the block made of it. */
    class Received<out R>(
        val value: R,
    ) : WebTransportDatagramReceive<R>

    /** The session is over, as [end] says; nothing is queued for it any more. */
    class SessionEnded(
        val end: WebTransportSessionEnd,
    ) : WebTransportDatagramReceive<Nothing>
}

/** What became of a datagram routed to a session. */
internal enum class Delivery {
    /** Queued for the session's reader, or handed to its receiver. */
    Delivered,

    /** Dropped: the session cannot take it now. */
    Dropped,
}

/**
 * One session's datagrams, on its connection's one datagram channel. Sends are common to both kinds; a session receives
 * either [Queued] (a bounded copy per datagram, `receive` suspends) or [Direct] (the lent bytes, valid only inside the
 * callback), so a session asking for the one cannot call the other.
 */
internal sealed class SessionDatagrams(
    protected val core: WebTransportSessionCore,
    private val link: QuicLink,
) {
    /** The session's id on the wire: the CONNECT stream's id. */
    val sessionId: Long get() = core.id.id

    // Stateless, so concurrent senders share it.
    private val prefixed = SessionPrefixed(core.id.id / 4)
    private val learned = AtomicReference<MaxPayload>(MaxPayload.Unknown)

    /** The largest payload learned so far. */
    fun maxPayload(): MaxPayload = learned.load()

    /** Queues [payload] as one datagram of this session, encoded straight into the core's send queue, never suspending. */
    fun send(payload: ReadBuffer): WebTransportDatagramSend {
        when (val now = core.state()) {
            is SessionState.Ended -> return WebTransportDatagramSend.SessionEnded(now.end)
            SessionState.NotEstablished -> return WebTransportDatagramSend.SessionNotEstablished
            SessionState.Pending, SessionState.Open, is SessionState.Draining -> Unit
        }
        return when (val sent = link.sendDatagram(payload, prefixed)) {
            DatagramSend.Sent -> WebTransportDatagramSend.Sent
            is DatagramSend.NotSent.QueueFull -> WebTransportDatagramSend.QueueFull(sent)
            is DatagramSend.NotSent.TooLarge -> {
                val most = maxOf(sent.maxBytes - prefixed.prefixBytes, 0)
                learn(most)
                WebTransportDatagramSend.TooLarge(most)
            }
            is DatagramSend.NotSent.Unavailable -> WebTransportDatagramSend.ConnectionUnavailable(sent)
        }
    }

    private fun learn(bytes: Int) {
        while (true) {
            val now = learned.load()
            if (now is MaxPayload.Known && now.bytes == bytes) return
            if (learned.compareAndSet(now, MaxPayload.Known(bytes))) return
        }
    }

    /** Takes a datagram [lent] (its payload from its position on) for this session. */
    internal abstract fun deliver(lent: ReadBuffer): Delivery

    /** The session ended: nothing will be delivered, and what was held is released. */
    internal abstract fun ended()

    /** A session whose datagrams are copied into a bounded queue and read with [receive]. */
    class Queued internal constructor(
        core: WebTransportSessionCore,
        link: QuicLink,
        private val pool: BufferPool,
        bound: DatagramQueueBound,
    ) : SessionDatagrams(core, link) {
        private val inbox = DatagramInbox(bound)

        /** Datagrams dropped, oldest first, because the queue was full. */
        val dropped: Long get() = inbox.dropped

        /** Suspends until a datagram is queued, lends [block] its payload, and releases it after; or answers the session's end. */
        suspend fun <R> receive(block: (ReadBuffer) -> R): WebTransportDatagramReceive<R> =
            when (val taken = inbox.await()) {
                is Taken.Datagram ->
                    try {
                        WebTransportDatagramReceive.Received(block(taken.copy.bytes))
                    } finally {
                        taken.copy.release()
                    }
                Taken.Closed, Taken.Empty -> WebTransportDatagramReceive.SessionEnded(core.awaitEnd())
            }

        override fun deliver(lent: ReadBuffer): Delivery {
            when (core.state()) {
                SessionState.Pending, SessionState.Open, is SessionState.Draining -> Unit
                SessionState.NotEstablished, is SessionState.Ended -> return Delivery.Dropped
            }
            val copy = pool.allocate(lent.remaining().coerceAtLeast(1))
            copy.write(lent)
            copy.resetForRead()
            return when (inbox.offer(DatagramCopy(copy))) {
                InboxOffer.Queued -> Delivery.Delivered
                InboxOffer.Closed -> Delivery.Dropped
            }
        }

        override fun ended() = inbox.close()
    }

    /** A session whose datagrams are lent to [receiver] on the connection's reader: it must not suspend or keep the bytes. */
    class Direct internal constructor(
        core: WebTransportSessionCore,
        link: QuicLink,
        private val receiver: (ReadBuffer) -> Unit,
    ) : SessionDatagrams(core, link) {
        override fun deliver(lent: ReadBuffer): Delivery {
            when (core.state()) {
                // Nothing buffers for a receiver: the draft lets a datagram before the 2xx be dropped.
                SessionState.Pending, SessionState.NotEstablished, is SessionState.Ended -> return Delivery.Dropped
                SessionState.Open, is SessionState.Draining -> Unit
            }
            try {
                receiver(lent)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (thrown: Throwable) {
                // A receiver that throws ends its own session only; the connection's other sessions keep their datagrams.
                core.settle(WebTransportSessionEnd.AbortedByLocal(WebTransportAbort.HandlerFailed(thrown)))
            }
            return Delivery.Delivered
        }

        override fun ended() = Unit
    }
}
