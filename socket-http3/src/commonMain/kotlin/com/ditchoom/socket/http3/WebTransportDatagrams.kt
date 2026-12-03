@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.socket.http3.codec.VarIntCodec
import com.ditchoom.socket.quic.Bytes
import com.ditchoom.socket.quic.DatagramSend
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

// A WebTransport session's datagrams (draft-ietf-webtrans-http3-17 §4.5): sent behind the session's Quarter Stream ID,
// received either queued (copied into the session's slot ring, read with `receive`) or lent to a callback (no copy, no
// suspension).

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
        /** The core's own answer. */
        val full: DatagramSend.NotSent.QueueFull,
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

/** What one look at a queued session's slot ring found, before any wait. */
internal sealed interface ReceivePoll<out R> {
    /** Nothing is queued: the reader waits for an arrival. */
    data object Empty : ReceivePoll<Nothing>

    /** The session ended: its ring is closed. */
    data object Ended : ReceivePoll<Nothing>
}

/** What a queued session's [SessionDatagrams.Queued.receive] answered. */
internal sealed interface WebTransportDatagramReceive<out R> : ReceivePoll<R> {
    /** One datagram's payload was read; [value] is what the block made of it. */
    class Received<out R>(
        val value: R,
    ) : WebTransportDatagramReceive<R>

    /** The session is over, as [end] says; nothing is queued for it any more. */
    class SessionEnded(
        val end: WebTransportSessionEnd,
    ) : WebTransportDatagramReceive<Nothing>

    /** Another receive of this session is under way: a session's datagrams have one reader at a time. */
    data object ReceiverBusy : WebTransportDatagramReceive<Nothing>
}

/** The session's answer to the core's full queue, made at the first one and kept, since the core's answer is one object. */
private sealed interface FullAnswer {
    data object NotSeen : FullAnswer

    class Seen(
        val answer: WebTransportDatagramSend.QueueFull,
    ) : FullAnswer
}

/** What became of a datagram routed to a session. */
internal enum class Delivery {
    /** Queued for the session's reader (the ring counts what it drops for want of room), or handed to its receiver. */
    Delivered,

    /** Dropped: the session cannot take it now. */
    Dropped,
}

/**
 * One session's datagrams, on its connection's one datagram channel. Sends are common to both kinds; a session receives
 * either [Queued] (copied into its slot ring, `receive` suspends) or [Direct] (the lent bytes, valid only inside the
 * callback), so a session asking for the one cannot call the other.
 */
internal sealed class SessionDatagrams(
    protected val core: WebTransportSessionCore,
    private val link: QuicLink,
) {
    /** The session's id on the wire: the CONNECT stream's id. */
    val sessionId: Long get() = core.id.id

    private val quarterId = core.id.id / 4
    private val prefixedBytes = SessionPrefixed(quarterId, Bytes)

    // The last value encoder's prefixed form, so a session that sends with one encoder makes it once; stateless, so shared.
    private val prefixedValue = AtomicReference<SessionPrefixed<*>>(prefixedBytes)
    private val learned = AtomicReference<MaxPayload>(MaxPayload.Unknown)
    private val fullAnswer = AtomicReference<FullAnswer>(FullAnswer.NotSeen)

    /** The largest payload learned so far. */
    fun maxPayload(): MaxPayload = learned.load()

    /** Queues [payload]'s remaining bytes as one datagram of this session, encoded straight into the core's send queue. */
    fun send(payload: ReadBuffer): WebTransportDatagramSend = sent(payload, prefixedBytes)

    /** Queues [value], encoded by [encoder] behind the session's id straight into the core's send queue, never suspending. */
    fun <T> send(
        value: T,
        encoder: Encoder<T>,
    ): WebTransportDatagramSend = sent(value, prefixedWith(encoder))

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
    ): WebTransportDatagramSend {
        when (val now = core.state()) {
            is SessionState.Ended -> return WebTransportDatagramSend.SessionEnded(now.end)
            SessionState.NotEstablished -> return WebTransportDatagramSend.SessionNotEstablished
            SessionState.Pending, SessionState.Open, is SessionState.Draining -> Unit
        }
        return when (val sent = link.sendDatagram(value, prefixed)) {
            DatagramSend.Sent -> WebTransportDatagramSend.Sent
            is DatagramSend.NotSent.QueueFull -> queueFull(sent)
            is DatagramSend.NotSent.TooLarge -> {
                val most = maxOf(sent.maxBytes - prefixed.prefixBytes, 0)
                learn(most)
                WebTransportDatagramSend.TooLarge(most)
            }
            is DatagramSend.NotSent.Unavailable -> WebTransportDatagramSend.ConnectionUnavailable(sent)
        }
    }

    private fun queueFull(full: DatagramSend.NotSent.QueueFull): WebTransportDatagramSend.QueueFull {
        val seen = fullAnswer.load()
        if (seen is FullAnswer.Seen && seen.answer.full === full) return seen.answer
        return WebTransportDatagramSend.QueueFull(full).also { fullAnswer.store(FullAnswer.Seen(it)) }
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

    /**
     * A session whose datagrams are copied into its slot ring and read with [receive], one reader at a time: a datagram
     * costs a copy and no allocation.
     */
    class Queued internal constructor(
        core: WebTransportSessionCore,
        link: QuicLink,
        factory: BufferFactory,
        bound: DatagramQueueBound,
    ) : SessionDatagrams(core, link) {
        private val ring = SessionDatagramRing(bound, factory)
        private val receiving = AtomicInt(FREE)

        /** Datagrams dropped, oldest first, because the ring was full. */
        val dropped: Long get() = ring.dropped

        /**
         * Lends [block] the oldest datagram's payload, suspending until one is queued, and answers what it made; or the
         * session's end. The payload is the ring's until [block] returns.
         */
        suspend fun <R> receive(block: (ReadBuffer) -> R): WebTransportDatagramReceive<R> {
            if (!receiving.compareAndSet(FREE, TAKEN)) return WebTransportDatagramReceive.ReceiverBusy
            val polled =
                try {
                    poll(block)
                } catch (thrown: Throwable) {
                    receiving.store(FREE)
                    throw thrown
                }
            // Every suspend call below is a tail call, so a receive that finds a datagram allocates no continuation.
            return when (polled) {
                is WebTransportDatagramReceive -> {
                    receiving.store(FREE)
                    polled
                }
                ReceivePoll.Empty -> awaited(block)
                ReceivePoll.Ended -> {
                    receiving.store(FREE)
                    sessionEnded()
                }
            }
        }

        /** The receive that found the ring empty: it holds the reader's place until it answers. */
        private suspend fun <R> awaited(block: (ReadBuffer) -> R): WebTransportDatagramReceive<R> {
            try {
                while (true) {
                    when (val polled = poll(block)) {
                        is WebTransportDatagramReceive -> return polled
                        ReceivePoll.Empty -> ring.awaitArrival()
                        ReceivePoll.Ended -> return sessionEnded()
                    }
                }
            } finally {
                receiving.store(FREE)
            }
        }

        private fun <R> poll(block: (ReadBuffer) -> R): ReceivePoll<R> =
            ring.take({ WebTransportDatagramReceive.Received(block(it)) }, { ReceivePoll.Empty }, { ReceivePoll.Ended })

        private suspend fun sessionEnded(): WebTransportDatagramReceive<Nothing> = WebTransportDatagramReceive.SessionEnded(core.awaitEnd())

        override fun deliver(lent: ReadBuffer): Delivery {
            when (core.state()) {
                SessionState.Pending, SessionState.Open, is SessionState.Draining -> Unit
                SessionState.NotEstablished, is SessionState.Ended -> return Delivery.Dropped
            }
            return when (ring.offer(lent)) {
                RingOffer.Queued, RingOffer.DroppedNewest -> Delivery.Delivered
                RingOffer.Closed -> Delivery.Dropped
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
