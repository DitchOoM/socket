@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.io.testkit.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.Arrival
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.LoopWake
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.RoomWake
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.SendWait
import com.ditchoom.io.datagram.got
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.io.datagram.sendEach
import com.ditchoom.io.datagram.tooLarge
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/** Whether a [MemoryDatagramLink] was closed. */
sealed interface MemoryLinkLife {
    data object Open : MemoryLinkLife

    data object Closed : MemoryLinkLife
}

/**
 * A small sample of a packet link of one's own, the whole of it on a queue in memory: what to read before writing one. Two ends made
 * by [pair]: what one sends the other receives, at most [room] datagrams waiting at a time, and a datagram larger than the
 * receiver's slot is dropped and counted by the receiver, as a socket's is. It wakes its loop ([LinkWaits.Callbacks]) when a datagram
 * arrived, when room came again after "no room", and when it is closed, and it is written with the helpers of
 * [sendEach] and [receiveEach] so that nothing here handles an offset.
 *
 * [Fault] makes it break one rule of the contract on purpose (see `DatagramLinkContract`): a kit that cannot fail the broken ends is no kit.
 */

class MemoryDatagramLink private constructor(
    private val inbound: Mailbox,
    private val outbound: Mailbox,
    private val wake: LoopWake,
    private val maxPayloadBytes: Int,
    private val fault: Fault,
    /** Who this end says every datagram it receives came from. */
    private val peerKey: PeerKey,
) : DatagramLink {
    /** A rule of the contract a sample breaks on purpose, so that the kit's failure is seen. */
    enum class Fault {
        /** Keeps every rule. */
        None,

        /** Never fires its wake: a loop that sleeps on it sleeps on. */
        ForgetsToWake,

        /** Does not fire its wake when room comes again after "no room". */
        ForgetsRoom,

        /** Goes on taking calls after it was closed: it settles records and fills slots. */
        TouchesAfterClose,
    }

    private val closed = AtomicInt(0)

    override val waits: LinkWaits = LinkWaits.Callbacks(wake)
    override val roomWake: RoomWake = RoomWake.Signalled

    override var sendWait: SendWait = SendWait.Open
        private set

    override fun maxPayload(peer: PeerKey): PayloadLimit = PayloadLimit.of(maxPayloadBytes)

    override fun send(records: SendRecords): SendResult {
        if (closed.load() == 1 && fault != Fault.TouchesAfterClose) return SendResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        val result =
            records.sendEach { memory, offset, length, _ ->
                if (length > maxPayloadBytes) {
                    RecordOutcome.Refused(DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown)
                } else if (outbound.put(memory, offset, length)) {
                    RecordOutcome.Sent
                } else {
                    RecordOutcome.WouldBlock
                }
            }
        sendWait = if (result is SendResult.Took && result.count < records.count) SendWait.SocketFull else SendWait.Open
        if (result is SendResult.Took && result.count > 0) outbound.announce()
        return result
    }

    override fun receive(into: ReceiveRecords): ReceiveResult {
        if (closed.load() == 1 && fault != Fault.TouchesAfterClose) return ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        val before = inbound.count()
        val result =
            into.receiveEach { index, memory, offset, room ->
                val length = inbound.peekLength()
                if (length < 0) {
                    Arrival.Nothing
                } else if (length > room) {
                    inbound.drop()
                    into.tooLarge(peerKey)
                } else {
                    inbound.take(memory, offset)
                    into.got(index, offset, length, peerKey)
                }
            }
        // Room for the other end's sends appeared.
        if (before > inbound.count()) inbound.roomAppeared()
        return result
    }

    override fun close(): LinkClosed {
        if (closed.compareAndSet(0, 1)) {
            inbound.roomAppeared()
            outbound.announce()
            fire()
        }
        return LinkClosed.Closed
    }

    private fun fire() {
        if (fault != Fault.ForgetsToWake) wake.fire()
    }

    /** What this end's other end does: puts [payload] in front of this end as if it had sent it. For a test rig. */
    fun arrive(payload: ReadBuffer) {
        inbound.putFrom(payload)
        inbound.announce()
    }

    /** What the other end has been sent and not read: for a test rig to read. */
    fun sentByUs(): Int = outbound.count()

    /** The other end reads one datagram of what this end sent, as its receive would: its length, or -1 when none waits. */
    fun takeSent(): Int = outbound.takeLength().also { if (it >= 0) outbound.roomAppeared() }

    /** How many datagrams wait for this end to read. */
    fun waiting(): Int = inbound.count()

    /** Whether the link was closed. */
    val life: MemoryLinkLife get() = if (closed.load() == 1) MemoryLinkLife.Closed else MemoryLinkLife.Open

    /** Gives the slots of both queues back: what the rig that made this link does last, when nothing uses it any more. */
    internal fun freeMemory() {
        inbound.free()
        outbound.free()
    }

    /** The other end's wake, fired by hand: what the other end's own close does. */
    internal fun announcements(): Mailbox = inbound

    /**
     * A queue of datagrams with a limit, made of [room] slots of [slotBytes] each, all made once: a send or a receive through it allocates nothing.
     * Its reader and its writer are woken through the two wakes.
     */
    internal class Mailbox(
        room: Int,
        private val slotBytes: Int,
    ) {
        private var room = room
        var readerWake: () -> Unit = {}
        var writerWake: () -> Unit = {}
        private val lock = AtomicInt(0)
        private var slots = Array(room) { BufferFactory.Default.allocate(slotBytes.coerceAtLeast(1).bytes) }
        private var lengths = IntArray(room)
        private var head = 0
        private var size = 0

        private inline fun <R> locked(block: () -> R): R {
            while (!lock.compareAndSet(0, 1)) {
                // the holder's turn is a few instructions
            }
            try {
                return block()
            } finally {
                lock.store(0)
            }
        }

        fun count(): Int = locked { size }

        fun peekLength(): Int = locked { if (size == 0) -1 else lengths[head] }

        fun put(
            memory: PlatformBuffer,
            offset: Int,
            length: Int,
        ): Boolean =
            locked {
                if (size >= room || length > slotBytes) return@locked false
                val at = (head + size) % room
                val copy = slots[at]
                for (i in 0 until length) copy[i] = memory[offset + i]
                lengths[at] = length
                size++
                true
            }

        fun putFrom(payload: ReadBuffer) {
            val length = payload.remaining()
            val start = payload.position()
            locked {
                check(length <= slotBytes) { "the mailbox slot has no room for $length bytes" }
                // What arrives by hand (the test's own) is never refused: the queue grows. What a link sends is bounded by [room] in [put].
                if (size >= room) grow()
                val at = (head + size) % room
                val copy = slots[at]
                for (i in 0 until length) copy[i] = payload[start + i]
                lengths[at] = length
                size++
            }
        }

        private fun grow() {
            val bigger = room * 2
            val moved =
                Array(bigger) { i ->
                    if (i <
                        size
                    ) {
                        slots[(head + i) % room]
                    } else {
                        BufferFactory.Default.allocate(slotBytes.coerceAtLeast(1).bytes)
                    }
                }
            val lengthsMoved = IntArray(bigger) { i -> if (i < size) lengths[(head + i) % room] else 0 }
            slots = moved
            lengths = lengthsMoved
            head = 0
            room = bigger
        }

        fun take(
            into: PlatformBuffer,
            offset: Int,
        ) {
            locked {
                val bytes = slots[head]
                for (i in 0 until lengths[head]) into[offset + i] = bytes[i]
                head = (head + 1) % room
                size--
            }
        }

        fun takeLength(): Int =
            locked {
                if (size == 0) return@locked -1
                val length = lengths[head]
                head = (head + 1) % room
                size--
                length
            }

        fun drop() {
            locked {
                head = (head + 1) % room
                size--
            }
        }

        /** Gives every slot back. Nothing may use the queue after it. */
        fun free() {
            locked {
                for (slot in slots) slot.freeNativeMemory()
                size = 0
            }
        }

        fun announce() = readerWake()

        fun roomAppeared() = writerWake()
    }

    companion object {
        /** Two ends of one link: what one sends the other receives. Each end's [waits] is its own [LoopWake]. */
        fun pair(
            room: Int = 8,
            maxPayload: Int = 1200,
            fault: Fault = Fault.None,
            otherFault: Fault = Fault.None,
            /** Who the first end says its datagrams came from: the address of the second end. */
            hearsFromSecond: PeerKey = PeerKey.Unknown,
            /** Who the second end says its datagrams came from: the address of the first end. */
            hearsFromFirst: PeerKey = PeerKey.Unknown,
        ): Pair<MemoryDatagramLink, MemoryDatagramLink> {
            val aToB = Mailbox(room, maxOf(maxPayload, 4096))
            val bToA = Mailbox(room, maxOf(maxPayload, 4096))
            val wakeA = LoopWake()
            val wakeB = LoopWake()
            val a = MemoryDatagramLink(bToA, aToB, wakeA, maxPayload, fault, hearsFromSecond)
            val b = MemoryDatagramLink(aToB, bToA, wakeB, maxPayload, otherFault, hearsFromFirst)
            // A datagram a end sent arrives at the other end; room that appeared when an end read is room for the other end's sends.
            aToB.readerWake = { if (b.fault != Fault.ForgetsToWake) wakeB.fire() }
            bToA.readerWake = { if (a.fault != Fault.ForgetsToWake) wakeA.fire() }
            aToB.writerWake = { if (a.fault != Fault.ForgetsToWake && a.fault != Fault.ForgetsRoom) wakeA.fire() }
            bToA.writerWake = { if (b.fault != Fault.ForgetsToWake && b.fault != Fault.ForgetsRoom) wakeB.fire() }
            return a to b
        }
    }
}

/**
 * The rig of a [MemoryDatagramLink]: [link] is the end under test, and its peer is played by the rig (it puts datagrams in front of the
 * link and takes what the link sent).
 */
class MemoryDatagramRig(
    fault: MemoryDatagramLink.Fault = MemoryDatagramLink.Fault.None,
    room: Int = 8,
) : DatagramLinkRig {
    override val link: MemoryDatagramLink = MemoryDatagramLink.pair(room = room, fault = fault).first
    override val news: LinkNews = LinkNews.of(link)
    private val stopped = AtomicInt(0)
    private val taken = AtomicInt(0)
    override val memory: RigMemory = RigMemory()

    override fun arrive(size: Int) {
        val payload = BufferFactory.Default.allocate(size.coerceAtLeast(1).bytes)
        for (i in 0 until size) payload[i] = (i and 0x7F).toByte()
        payload.setLimit(size)
        // The link copies it into a slot of its own.
        link.arrive(payload)
        payload.freeNativeMemory()
    }

    override fun dispose() {
        link.freeMemory()
        memory.freeAll()
    }

    private fun take() {
        while (stopped.load() == 0 && link.takeSent() >= 0) taken.incrementAndFetch().let { }
    }

    override fun peerTook(): Int {
        take()
        return taken.exchange(0)
    }

    override val room: RoomControl =
        RoomControl.Controlled(
            stop = { stopped.store(1) },
            resume = {
                stopped.store(0)
                take()
            },
        )
}
