@file:OptIn(InternalIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.LentAfterScope
import com.ditchoom.io.LentDsl
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.chunk.Leases
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.EngineApi

/**
 * One received datagram, lent to the block of [receive] / [receiveEach]: the endpoint's own receive memory, valid only while the
 * block runs. Everything here, [peer] and the control-plane fields included, throws [com.ditchoom.io.LentAfterScope] once the
 * block has ended. [copy] (garbage-collected memory, nothing to close) or [retain] (segments the caller must close) is the only
 * way to keep the bytes; keep [peer] by reading it (a [SocketAddress] is a value that outlives the block).
 *
 * One instance per endpoint serves every datagram that endpoint receives, so a receive allocates nothing per datagram. A
 * reference kept past the block is refused until the endpoint lends its next datagram, and then names that one: do not keep it.
 *
 * The control-plane fields carry the §7.2 typed absent states ([Ecn.Unknown], [LocalAddress.Unknown], [HopLimit.Unknown]) when
 * the platform cannot report them; whether one is ever populated is the endpoint's capabilities.
 */
@LentDsl
@ExperimentalIoApi
class ReceivedDatagram
    @InternalIoApi
    constructor() {
        private var lease: Long = NOT_LENT
        private var from: SocketAddress = UNSET_PEER
        private var tosEcn: Ecn = Ecn.Unknown
        private var local: LocalAddress = LocalAddress.Unknown
        private var hops: HopLimit = HopLimit.Unknown

        /** The source endpoint. On a connected source this equals [Datagrams.OnePeer.peer]. */
        val peer: SocketAddress get() = lent { from }

        /** Received ECN codepoint, or [Ecn.Unknown] if the platform cannot report it. */
        val ecn: Ecn get() = lent { tosEcn }

        /** Which local IP received this datagram (IP_PKTINFO), or [LocalAddress.Unknown]. */
        val localAddress: LocalAddress get() = lent { local }

        /** Received TTL / hop limit, or [HopLimit.Unknown]. */
        val hopLimit: HopLimit get() = lent { hops }

        /** The message bytes, lent: read them in place. One datagram is one message, whole. */
        val payload: Lent get() = lent { Lent(lease) }

        /** Reads the datagram into a buffer of the caller's own, ready to read; garbage collected, so there is nothing to close. */
        fun copy(factory: BufferFactory = BufferFactory.Default): PlatformBuffer = payload.copy(factory)

        /** Keeps the datagram past the block as segments the caller owns and must close. */
        fun retain(): ByteSegments = payload.retain()

        /** The bytes themselves, for a protocol's own parser; nothing guards a use of them after the block. */
        @EngineApi
        fun unguarded(): ReadBuffer = payload.unguarded()

        /** Engine side: the next datagram, [bytes] being its readable window, until [end]. */
        @InternalIoApi
        fun lend(
            lease: Long,
            peer: SocketAddress,
            ecn: Ecn,
            localAddress: LocalAddress,
            hopLimit: HopLimit,
        ) {
            this.lease = lease
            from = peer
            tosEcn = ecn
            local = localAddress
            hops = hopLimit
        }

        /** Engine side: the block ended. */
        @InternalIoApi
        fun end() {
            lease = NOT_LENT
            from = UNSET_PEER
            local = LocalAddress.Unknown
        }

        private inline fun <T> lent(read: () -> T): T {
            // 0 is no lease at all, and a slot of the lease table that was never lent holds 0 as well: the table cannot tell, so ask here.
            if (lease == NOT_LENT) throw LentAfterScope()
            Leases.check(lease)
            return read()
        }

        private companion object {
            const val NOT_LENT = 0L
            val UNSET_PEER = SocketAddress(IpAddress.V4(0), Port(1))
        }
    }

/**
 * What one block-form receive came to: no outcome is an exception. [Received] carries what the block made of the datagram;
 * [Closed] says the endpoint will deliver no more, and how it ended.
 */
@ExperimentalIoApi
sealed interface DatagramReceipt<out R> {
    /** A datagram was received and the block ran on it: [value] is what it made. */
    @Value
    class Received<out R>(
        val value: R,
    ) : DatagramReceipt<R> {
        override fun toString(): String = "Received($value)"
    }

    /**
     * The endpoint will produce no further datagrams: it ended as [end] says, the same [End] a stream, a message channel or a
     * connection ends with, on every transport.
     *
     * - [End.ByUs]: this side closed it.
     * - [End.ByPeer]: the peer ended the connection under it (QUIC, WebTransport), with its code. A UDP socket has no such end.
     * - [End.Lost]: the system took the socket ([com.ditchoom.outcome.LossKind.DestroyedByOs]: open a new one), the connection was
     *   lost, or the platform failed it, with the failure as its cause: no file descriptor left for the socket is
     *   `TransportFailure.Resource.DescriptorsExhausted`, whose kind is [com.ditchoom.outcome.FailureKind.Busy].
     * - [End.Threw]: code on this side threw, which is a bug.
     *
     * Every later receive answers the same end.
     */
    @Value
    class Closed(
        val end: End = LinkFailures.weClosed,
    ) : DatagramReceipt<Nothing>,
        ReceiveStep {
        override fun toString(): String = "Closed($end)"
    }
}

/** What an engine's one receive step came to: a datagram was handed to the handler, or the endpoint ended. */
@InternalIoApi
sealed interface ReceiveStep {
    /** The handler ran on one datagram. */
    data object Delivered : ReceiveStep

    /** A receive was already under way on this endpoint: the caller broke the one-receiver contract, and nothing was received. */
    data object Overlapped : ReceiveStep
}

/**
 * Thrown by [receive] and [receiveEach] when a receive starts while another is still under way on the same endpoint: receives
 * are confined to one coroutine. Nothing was received and the running receive is undisturbed.
 */
class ConcurrentReceiveException :
    IllegalStateException("a receive is already under way on this endpoint; confine receives to one coroutine")

/** What an engine hands each received datagram to, once, on the thread the receive resumed on. */
@InternalIoApi
fun interface DatagramHandler {
    fun handle(datagram: ReceivedDatagram)
}

/**
 * Lends an engine's receive memory to a handler as a [ReceivedDatagram]: one per endpoint, so a receive allocates nothing.
 * One receiver at a time, as for the endpoint.
 */
@InternalIoApi
class DatagramLender {
    private val stripe = Leases.stripe()
    private val view = ReceivedDatagram()

    /** Runs [handler] on [bytes] (the datagram's readable window) as a datagram from [peer]; the lease ends however it returns. */
    fun lend(
        bytes: ReadBuffer,
        peer: SocketAddress,
        ecn: Ecn,
        localAddress: LocalAddress,
        hopLimit: HopLimit,
        handler: DatagramHandler,
    ): ReceiveStep {
        val lease = Leases.lend(bytes, stripe)
        view.lend(lease, peer, ecn, localAddress, hopLimit)
        try {
            handler.handle(view)
        } finally {
            view.end()
            Leases.end(lease)
        }
        return ReceiveStep.Delivered
    }
}

/**
 * Suspends until a datagram arrived, runs [block] once on it, and answers what it made, or [DatagramReceipt.Closed] once the endpoint
 * ends. The datagram is valid only inside [block]; [ReceivedDatagram.copy] or [ReceivedDatagram.retain] what must outlive it.
 * Confine receives to one coroutine. A receive cancelled before the datagram is taken takes nothing.
 *
 * ```kotlin given="channel: Datagrams.OnePeer, use: (Int) -> Unit, stop: (End) -> Unit"
 * when (val r = channel.receive { it.payload.readInt() }) {
 *     is DatagramReceipt.Received -> use(r.value)
 *     is DatagramReceipt.Closed -> stop(r.end)
 * }
 * ```
 */
@OptIn(InternalIoApi::class)
suspend inline fun <R : Any> DatagramReceiver.receive(crossinline block: (ReceivedDatagram) -> R): DatagramReceipt<R> {
    val once = ReceiveOnce<R>()
    val handler = DatagramHandler { datagram -> once.put(block(datagram)) }
    if (inARow.turnDue()) inARow.giveTurn()
    return when (val step = receiveStep(handler)) {
        ReceiveStep.Delivered -> DatagramReceipt.Received(once.take())
        is DatagramReceipt.Closed -> step
        ReceiveStep.Overlapped -> throw ConcurrentReceiveException()
    }
}

/**
 * Receives datagram after datagram until the endpoint ends, and answers why: [each] runs on each, in order, on the thread the
 * receive resumed on. A datagram is valid only while [each] runs. What [each] throws ends the receive and is rethrown. The loop
 * allocates nothing per datagram.
 *
 * ```kotlin given="channel: Datagrams.AnyPeer, echo: (Any, Int) -> Unit"
 * channel.receiveEach { datagram -> echo(datagram.peer, datagram.payload.readInt()) }
 * ```
 */
@OptIn(InternalIoApi::class)
suspend inline fun DatagramReceiver.receiveEach(crossinline each: (ReceivedDatagram) -> Unit): DatagramReceipt.Closed {
    val handler = DatagramHandler { datagram -> each(datagram) }
    while (true) {
        if (inARow.turnDue()) inARow.giveTurn()
        when (val step = receiveStep(handler)) {
            ReceiveStep.Delivered -> Unit
            is DatagramReceipt.Closed -> return step
            ReceiveStep.Overlapped -> throw ConcurrentReceiveException()
        }
    }
}

/** The one value a [receive] block made, held between the handler and the answer. */
@PublishedApi
@InternalIoApi
internal class ReceiveOnce<R : Any> {
    private var made: Any = Unmade

    fun put(value: R) {
        made = value
    }

    @Suppress("UNCHECKED_CAST")
    fun take(): R = made as R

    private object Unmade
}
