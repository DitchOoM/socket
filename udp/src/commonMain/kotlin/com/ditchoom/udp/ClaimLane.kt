@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalDatagramApi::class, ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.datagram.ReceivedDatagram
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.resume

// The routing half of a shared port (see [share]): a 256-entry table from first byte to the claims over it, one preallocated
// ring per handle, and the one send a shared socket allows at a time. Nothing here allocates per datagram: a datagram is read
// from the socket's lent memory, copied into a slot that exists, and announced by one store.

/** Where a routed datagram goes: a claim's handle, or the policy for what no claim covers. */
internal sealed interface Destination {
    /** Takes [datagram] on the port's one reader: it is lent, so what must outlive the call is copied. */
    fun accept(datagram: ReceivedDatagram)
}

/** The claims over one first byte, in the order they were made, and what takes the datagram when none admits its sender. */
internal class Route(
    private val lanes: Array<Lane>,
    private val sources: Array<ClaimSources>,
    private val fallback: UnclaimedDestination,
) {
    /** The destination for a datagram from [from]: the claim that admits it, else the unclaimed policy. */
    fun pick(from: SocketAddress): Destination {
        for (i in lanes.indices) if (sources[i].admits(from)) return lanes[i]
        return fallback
    }
}

/** The 256-entry table: one index by the datagram's first byte, no search, no allocation. */
internal class Router(
    private val table: Array<Route>,
    val counts: SharedCounters,
) {
    fun route(datagram: ReceivedDatagram) {
        val bytes = datagram.unguarded()
        if (bytes.remaining() < 1) {
            counts.empty.incrementAndFetch().let { }
            return
        }
        val firstByte = bytes[bytes.position()].toInt() and 0xFF
        table[firstByte].pick(datagram.peer).accept(datagram)
    }
}

/** What happens to a datagram no claim covers. */
internal class UnclaimedDestination(
    private val policy: Unclaimed,
    private val counts: SharedCounters,
) : Destination {
    override fun accept(datagram: ReceivedDatagram) {
        when (policy) {
            Unclaimed.Drop -> counts.unclaimed.incrementAndFetch().let { }
            is Unclaimed.Deliver -> policy.handler.handle(datagram)
        }
    }
}

/** The drop tallies that belong to no one claim. One writer (the reader), any reader. */
internal class SharedCounters {
    val unclaimed = AtomicLong(0)
    val empty = AtomicLong(0)
    val oversize = AtomicLong(0)

    fun snapshot(lanes: Array<Lane>): SharedDropCounts =
        SharedDropCounts(
            unclaimed = unclaimed.load(),
            empty = empty.load(),
            oversize = oversize.load(),
            byClaim = lanes.associate { it.name to it.droppedCount() },
        )
}

/** Where a handle is in its life. */
internal enum class LanePhase {
    /** Made by a [share] block that has not answered yet. */
    Unopened,

    /** Routed to, receiving, sending. */
    Open,

    /** The handle was closed: its stack is gone, the port serves the others. */
    Detached,

    /** The port ended. */
    Ended,
}

/** Who is parked waiting for a datagram. */
private sealed interface Waiter {
    data object Nobody : Waiter

    class Parked(
        val continuation: CancellableContinuation<Unit>,
    ) : Waiter
}

private val NO_PEER: SocketAddress = SocketAddress(IpAddress.V4(0), Port(1))

private const val NO_HOP_LIMIT = -1

/**
 * One claim's handle: an [AnyPeerDatagramChannel] over the shared socket. Its inbox is a ring of preallocated slots with ONE
 * producer (the port's reader) and ONE consumer (the stack's one receiver): the two meet only at two counters, so the ring
 * needs no lock. A full ring drops the datagram that arrives, counted.
 */
internal class Lane(
    private val channel: AnyPeerDatagramChannel,
    val name: String,
    limits: ShareLimits,
    factory: BufferFactory,
    private val core: PortCore,
) : AnyPeerDatagramChannel,
    Destination {
    private val slotCount = limits.inboxSlots
    private val slotBytes = limits.slotBytes.inWholeBytes.toInt()
    private val slots: Array<PlatformBuffer> = Array(slotCount) { factory.allocate(limits.slotBytes) }
    private val peers = Array(slotCount) { NO_PEER }
    private val ecns = Array<Ecn>(slotCount) { Ecn.Unknown }

    // The two value types are kept as what they hold: an array of them would box each one stored, one object per datagram.
    private val locals = Array(slotCount) { NO_PEER }
    private val hops = IntArray(slotCount) { NO_HOP_LIMIT }

    /** Datagrams taken from the ring so far. */
    private val head = AtomicLong(0)

    /** Datagrams put in the ring so far. */
    private val tail = AtomicLong(0)
    private val dropped = AtomicLong(0)
    private val receiving = AtomicInt(0)
    private val waiter = AtomicReference<Waiter>(Waiter.Nobody)
    private val lender = DatagramLender()

    /** The datagrams taken in a row that were in the ring already. */
    private val inline = InlineRun()

    /** How the handle ended: closed by its owner, until the port ends first. */
    private val closedAs = AtomicReference(DatagramReceipt.Closed())

    val phase = AtomicReference(LanePhase.Unopened)
    val outbox = Outbox(factory, limits)

    fun droppedCount(): Long = dropped.load()

    override val localAddress: SocketAddress get() = channel.localAddress
    override val capabilities: DatagramCapabilities get() = channel.capabilities
    override val maxPayload: ByteCount get() = channel.maxPayload
    override val delivery: DatagramDelivery get() = channel.delivery
    override val isOpen: Boolean get() = phase.load() == LanePhase.Open && channel.isOpen

    /** The port's reader: a datagram routed here. */
    override fun accept(datagram: ReceivedDatagram) {
        if (phase.load() != LanePhase.Open) {
            dropped.incrementAndFetch().let { }
            return
        }
        val source = datagram.unguarded()
        if (source.remaining() > slotBytes) {
            core.counts.oversize
                .incrementAndFetch()
                .let { }
            return
        }
        val t = tail.load()
        if (t - head.load() >= slotCount) {
            dropped.incrementAndFetch().let { }
            return
        }
        val index = (t % slotCount).toInt()
        val start = source.position()
        slots[index].resetForWrite()
        slots[index].write(source)
        source.position(start)
        slots[index].resetForRead()
        peers[index] = datagram.peer
        ecns[index] = datagram.ecn
        locals[index] = datagram.localAddress.fold(known = { it }, unknown = { NO_PEER })
        hops[index] = datagram.hopLimit.fold(known = { it }, unknown = { NO_HOP_LIMIT })
        tail.store(t + 1)
        wake()
    }

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        if (!receiving.compareAndSet(0, 1)) return ReceiveStep.Overlapped
        try {
            if (!core.enter()) return closedAs.load()
            try {
                while (true) {
                    if (inline.owesTurn()) inline.giveTurn()
                    if (phase.load() != LanePhase.Open) return closedAs.load()
                    val h = head.load()
                    if (h < tail.load()) {
                        inline.answered()
                        val index = (h % slotCount).toInt()
                        try {
                            return lender.lend(slots[index], peers[index], ecns[index], localOf(index), hopLimitOf(index), handler)
                        } finally {
                            head.store(h + 1)
                        }
                    }
                    park()
                }
            } finally {
                core.leave()
            }
        } finally {
            receiving.store(0)
        }
    }

    private fun localOf(index: Int): LocalAddress = if (locals[index] === NO_PEER) LocalAddress.Unknown else LocalAddress.of(locals[index])

    private fun hopLimitOf(index: Int): HopLimit = if (hops[index] == NO_HOP_LIMIT) HopLimit.Unknown else HopLimit.of(hops[index])

    private suspend fun park() {
        suspendCancellableCoroutine { continuation ->
            val parked = Waiter.Parked(continuation)
            waiter.store(parked)
            // A datagram or an end that arrived between the check and the store has no one to wake: look again after publishing.
            if (head.load() < tail.load() || phase.load() != LanePhase.Open) {
                if (waiter.compareAndSet(parked, Waiter.Nobody)) continuation.resume(Unit)
            }
        }
    }

    private fun wake() {
        val w = waiter.load()
        if (w is Waiter.Parked && waiter.compareAndSet(w, Waiter.Nobody)) w.continuation.resume(Unit)
    }

    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = core.send(this, to, payload, options)

    /** Detaches this handle only: its datagrams are dropped from now on and the socket serves the others. */
    override fun close() {
        if (phase.compareAndSet(LanePhase.Open, LanePhase.Detached)) wake()
    }

    fun open() {
        phase.store(LanePhase.Open)
    }

    /** The port ended as [how]; a handle that was closed before keeps its own end. */
    fun end(how: DatagramReceipt.Closed) {
        if (phase.load() != LanePhase.Detached) closedAs.store(how)
        phase.store(LanePhase.Ended)
        wake()
    }

    /** Frees the memory: nobody holds the port any more, or it never opened. */
    fun release() {
        slots.forEach { it.freeNativeMemory() }
        outbox.release()
    }
}

/** One handle's queue of datagrams to send while another's send holds the socket: one producer (its sender), one consumer (the one holding the socket). */
internal class Outbox(
    factory: BufferFactory,
    limits: ShareLimits,
) {
    private val slotCount = limits.outboxSlots
    private val slotBytes = limits.slotBytes.inWholeBytes.toInt()
    private val slots: Array<PlatformBuffer> = Array(slotCount) { factory.allocate(limits.slotBytes) }
    private val targets = Array(slotCount) { NO_PEER }
    private val optionsOf = Array(slotCount) { DatagramSendOptions.Default }
    private val head = AtomicLong(0)
    private val tail = AtomicLong(0)

    fun isEmpty(): Boolean = head.load() == tail.load()

    /** Copies [payload] into the next slot, or answers false when the payload is larger than a slot or every slot is taken. */
    fun offer(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): Boolean {
        if (payload.remaining() > slotBytes) return false
        val t = tail.load()
        if (t - head.load() >= slotCount) return false
        val index = (t % slotCount).toInt()
        val start = payload.position()
        slots[index].resetForWrite()
        slots[index].write(payload)
        payload.position(start)
        slots[index].resetForRead()
        targets[index] = to
        optionsOf[index] = options
        tail.store(t + 1)
        return true
    }

    /** Sends every queued datagram over [channel], oldest first. A datagram the socket refuses is lost like one the network drops. */
    fun drain(channel: AnyPeerDatagramChannel) {
        while (true) {
            val h = head.load()
            if (h == tail.load()) return
            val index = (h % slotCount).toInt()
            try {
                val _ = channel.send(targets[index], slots[index], optionsOf[index])
            } catch (_: DatagramSendException) {
                // It was answered Sent when it was queued; a refusal that is not a drop is the same as the network losing it.
            } finally {
                head.store(h + 1)
            }
        }
    }

    fun release() {
        slots.forEach { it.freeNativeMemory() }
    }
}

/**
 * What the handles of one port share: the hold on their memory and the one send the socket takes at a time.
 *
 * **Memory.** The port holds it from open to the end of the reader, and a receive or a send holds it while it touches a slot, so
 * a close can never free memory a handle is reading. The last to let go frees.
 *
 * **Sends.** The socket takes one send at a time ("confine sends to one coroutine"), and a shared port has several senders by
 * definition. Whoever finds the socket free ([token]) sends at once and, before letting go, sends what others queued meanwhile;
 * whoever finds it busy queues in its own outbox and is answered Sent, which is true: the datagram is taken and goes out, in
 * order, as the holder finishes. No sender waits and none is told a false answer.
 */
internal class PortCore(
    private val channel: AnyPeerDatagramChannel,
) {
    val counts = SharedCounters()
    private var lanes: Array<Lane> = emptyArray()
    private val holds = AtomicInt(1)
    private val token = AtomicInt(FREE)

    fun open(opened: Array<Lane>) {
        lanes = opened
        opened.forEach { it.open() }
    }

    /** Takes a hold on the memory: false once the port is over and the memory freed. */
    fun enter(): Boolean {
        while (true) {
            val now = holds.load()
            if (now == 0) return false
            if (holds.compareAndSet(now, now + 1)) return true
        }
    }

    fun leave() {
        if (holds.decrementAndFetch() == 0) lanes.forEach { it.release() }
    }

    /** The reader ended: the port's own hold goes. */
    fun retire() = leave()

    fun send(
        lane: Lane,
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend {
        if (!enter()) return DatagramSend.Dropped.Closed
        try {
            if (lane.phase.load() != LanePhase.Open) return DatagramSend.Dropped.Closed
            if (lane.outbox.isEmpty() && token.compareAndSet(FREE, HELD)) {
                try {
                    return channel.send(to, payload, options)
                } finally {
                    drainAndRelease()
                }
            }
            if (!lane.outbox.offer(to, payload, options)) return DatagramSend.Dropped.Full
            help()
            return DatagramSend.Sent
        } finally {
            leave()
        }
    }

    private fun drainAndRelease() {
        try {
            lanes.forEach { it.outbox.drain(channel) }
        } finally {
            token.store(FREE)
        }
        help()
    }

    /** Sends what is queued when the socket is free; a holder that is busy will see it when it lets go. */
    private fun help() {
        while (lanes.any { !it.outbox.isEmpty() } && token.compareAndSet(FREE, HELD)) {
            try {
                lanes.forEach { it.outbox.drain(channel) }
            } finally {
                token.store(FREE)
            }
        }
    }

    private companion object {
        const val FREE = 0
        const val HELD = 1
    }
}
