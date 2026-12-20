@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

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
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.chunk.Leases
import com.ditchoom.outcome.Delivery
import com.ditchoom.outcome.Value
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.DatagramSend
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NotNow
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.jvm.JvmInline

// A WebTransport session's datagrams (draft-ietf-webtrans-http3-17 §4.5): sent behind the session's Quarter Stream ID,
// received either queued (copied into the session's slot ring, read with `receive`) or lent to a callback (no copy, no
// suspension).

/**
 * The largest payload one datagram carries, as this session last learned it. The core has no accessor for it, because it
 * moves with the path MTU: it is learned from a refusal ([WebTransportNeverThis.TooLarge]).
 */
sealed interface MaxPayload {
    /** No send has been refused for size yet, so the limit has not been seen. */
    data object Unknown : MaxPayload

    /** The last refusal said [bytes] fit. It can have moved since; the core's answer to the next send is the authority. */
    @Value
    class Known(
        val bytes: ByteCount,
    ) : MaxPayload
}

/**
 * What one send of a session's datagram came to: [Queued], or a [WebTransportGone], [WebTransportNotNow] or
 * [WebTransportNeverThis] reason. None is an exception.
 */
sealed interface WebTransportDatagramSend : Delivery {
    /** In our queue, not on the wire yet; a datagram is never retransmitted. */
    data object Queued : WebTransportDatagramSend, Delivery.Pending.Queued

    /** Nothing was queued. */
    sealed interface NotSent :
        WebTransportDatagramSend,
        Delivery.Undelivered.NotSent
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

/**
 * What a queued session's [SessionDatagrams.Queued.receive] answered: the value its block made of one datagram, or why
 * there was none. Shaped as a stream's read is, so a receive whose block returns a reference (or [Unit]) allocates
 * nothing for its answer; a primitive the block returns is boxed as any generic value is.
 */
@JvmInline
value class WebTransportDatagramReceive<out R>
    @PublishedApi
    internal constructor(
        @PublishedApi internal val held: Any?,
    ) {
        /** [received] of the block's value, or [notReceived] of why there was none. */
        inline fun <T> fold(
            received: (R) -> T,
            notReceived: (NotReceived) -> T,
        ): T =
            when (val now = held) {
                is NotReceived -> notReceived(now)
                is Kept -> {
                    @Suppress("UNCHECKED_CAST")
                    received(now.value as R)
                }
                else -> {
                    @Suppress("UNCHECKED_CAST")
                    received(now as R)
                }
            }

        /** Why a receive had no datagram. */
        sealed interface NotReceived

        /** The session is over, as [end] says; nothing is queued for it any more. */
        @Value
        class SessionEnded(
            val end: WebTransportSessionEnd,
        ) : NotReceived

        /** Another receive of this session is under way: a session's datagrams have one reader at a time. */
        data object ReceiverBusy : NotReceived

        /** A block's value that is itself a [NotReceived], or a ring marker, kept apart from the reason a receive had none. */
        @PublishedApi
        internal class Kept(
            val value: Any?,
        )

        companion object {
            /** A receive whose block made [value]. */
            @PublishedApi
            internal fun <R> received(value: R): WebTransportDatagramReceive<R> =
                WebTransportDatagramReceive(if (value is NotReceived || value is RingLook) Kept(value) else value)

            /** A receive that had no datagram, for [why]. */
            @PublishedApi
            internal fun notReceived(why: NotReceived): WebTransportDatagramReceive<Nothing> = WebTransportDatagramReceive(why)
        }
    }

/** What one look at a queued session's slot ring found when it found no datagram, before any wait. */
@PublishedApi
internal enum class RingLook {
    /** Nothing is queued: the reader waits for an arrival. */
    Empty,

    /** The session ended: its ring is closed. */
    Ended,
}

/** The session's answer to the core's full queue, made at the first one and kept, since the core's answer is one object. */
private sealed interface FullAnswer {
    data object NotSeen : FullAnswer

    class Seen(
        val answer: WebTransportNotNow.QueueFull,
    ) : FullAnswer
}

/** What became of a datagram routed to a session. */
internal enum class DatagramHandoff {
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
sealed class SessionDatagrams(
    @PublishedApi
    internal val core: WebTransportSessionCore,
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

    /** Queues the lent bytes of a datagram receive as one datagram of this session, in place: an echo is `receiveEach { send(this) }`. */
    @OptIn(InternalIoApi::class)
    fun send(lent: Lent): WebTransportDatagramSend = send(lent.unguarded())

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
            is SessionState.Ended -> return WebTransportGone.SessionEnded(now.end)
            SessionState.NotEstablished -> return WebTransportGone.SessionNotEstablished
            SessionState.Pending, SessionState.Open, is SessionState.Draining -> Unit
        }
        return when (val sent = link.sendDatagram(value, prefixed)) {
            DatagramSend.Queued -> WebTransportDatagramSend.Queued
            is NotNow.QueueFull -> queueFull(sent)
            is NeverThis.TooLarge -> {
                val most = (sent.maxBytes - prefixed.prefixBytes.bytes).coerceAtLeast(ByteCount.ZERO)
                learn(most)
                WebTransportNeverThis.TooLarge(sent.neededBytes - prefixed.prefixBytes.bytes, most)
            }
            Gone.NotNegotiated -> WebTransportGone.NotNegotiated
            is Gone.ConnectionEnded -> WebTransportGone.SessionEnded(WebTransportSessionEnd.ConnectionEnded(sent.end))
        }
    }

    private fun queueFull(full: NotNow.QueueFull): WebTransportNotNow.QueueFull {
        val seen = fullAnswer.load()
        if (seen is FullAnswer.Seen && seen.answer.full === full) return seen.answer
        return WebTransportNotNow.QueueFull(full).also { fullAnswer.store(FullAnswer.Seen(it)) }
    }

    private fun learn(bytes: ByteCount) {
        while (true) {
            val now = learned.load()
            if (now is MaxPayload.Known && now.bytes == bytes) return
            if (learned.compareAndSet(now, MaxPayload.Known(bytes))) return
        }
    }

    /** Takes a datagram [lent] (its payload from its position on) for this session. */
    internal abstract fun deliver(lent: ReadBuffer): DatagramHandoff

    /** The session ended: nothing will be delivered, and what was held is released. */
    internal abstract fun ended()

    /**
     * A session whose datagrams are copied into its slot ring and read with [receive], one reader at a time: a datagram
     * costs a copy and no allocation.
     */
    @Value
    class Queued internal constructor(
        private val sessionCore: WebTransportSessionCore,
        private val quicLink: QuicLink,
        private val factory: BufferFactory,
        private val bound: DatagramQueueBound,
    ) : SessionDatagrams(sessionCore, quicLink) {
        @PublishedApi
        internal val ring = SessionDatagramRing(bound, factory)
        private val receiving = AtomicInt(FREE)

        /** Datagrams dropped, oldest first, because the ring was full. */
        val dropped: Long get() = ring.dropped

        /**
         * Lends [block] the oldest datagram's payload as its receiver, suspending until one is queued, and answers what it
         * made; or the session's end. The payload is the ring's, lent guarded as a stream read's bytes are: valid only while
         * [block] runs, and a use after, a later datagram's included, throws [com.ditchoom.io.LentAfterScope]. [Lent.copy] what
         * must outlive it. Inline, as a stream's receive is: a suspend function answering a value class unboxes what each
         * suspend call it makes answers, so none is a tail call and every call would make a continuation, datagram or not.
         *
         * ```
         * session.datagrams.receive { handle(readInt()) }
         * ```
         *
         * The ring holds one datagram a slot, so a receive takes one, where a connection's datagram receive takes a batch.
         */
        @OptIn(ExperimentalContracts::class, InternalIoApi::class)
        suspend inline fun <R> receive(block: Lent.() -> R): WebTransportDatagramReceive<R> {
            contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
            if (!claimReader()) return WebTransportDatagramReceive.notReceived(WebTransportDatagramReceive.ReceiverBusy)
            val stripe = Leases.stripe()
            val polled =
                try {
                    var now: Any? = RingLook.Empty
                    while (now === RingLook.Empty) {
                        // The answer's held value, never its box, crosses [take]'s generic return; else a [RingLook].
                        now =
                            ring.take(
                                {
                                    val lease = Leases.lend(it, stripe)
                                    try {
                                        WebTransportDatagramReceive.received(Lent(lease).block()).held
                                    } finally {
                                        Leases.end(lease)
                                    }
                                },
                                { RingLook.Empty },
                                { RingLook.Ended },
                            )
                        if (now === RingLook.Empty) ring.awaitArrival()
                    }
                    now
                } finally {
                    releaseReader()
                }
            return if (polled === RingLook.Ended) sessionEnded() else WebTransportDatagramReceive(polled)
        }

        /**
         * [receive] again and again until the session ends or another receive runs, and answers why: [each] runs on every
         * datagram in turn, lent as [receive] lends it.
         *
         * ```
         * session.datagrams.receiveEach { handle(readInt()) }
         * ```
         */
        suspend inline fun receiveEach(each: Lent.() -> Unit): WebTransportDatagramReceive.NotReceived {
            while (true) receive(each).fold({ }, { return it })
        }

        /** Takes the reader's place for [receive]; false when another receive holds it. */
        @PublishedApi
        internal fun claimReader(): Boolean = receiving.compareAndSet(FREE, TAKEN)

        /** Gives the reader's place back once [receive] has its answer, or was cancelled. */
        @PublishedApi
        internal fun releaseReader() = receiving.store(FREE)

        @PublishedApi
        internal suspend fun sessionEnded(): WebTransportDatagramReceive<Nothing> =
            WebTransportDatagramReceive.notReceived(WebTransportDatagramReceive.SessionEnded(core.awaitEnd()))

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
    @Value
    class Direct internal constructor(
        private val sessionCore: WebTransportSessionCore,
        private val quicLink: QuicLink,
        private val receiver: WebTransportDatagramReceiver,
    ) : SessionDatagrams(sessionCore, quicLink) {
        override fun deliver(lent: ReadBuffer): DatagramHandoff {
            when (core.state()) {
                // Nothing buffers for a receiver: the draft lets a datagram before the 2xx be dropped.
                SessionState.Pending, SessionState.NotEstablished, is SessionState.Ended -> return DatagramHandoff.Dropped
                SessionState.Open, is SessionState.Draining -> Unit
            }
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
        @OptIn(InternalIoApi::class)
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
