package com.ditchoom.quic.quiche.link

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.ArrivedHopLimit
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.EcnMark
import com.ditchoom.io.datagram.KernelArrival
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.udp.ArrivedOn
import com.ditchoom.quic.quiche.core.udp.BatchCapability
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.MAX_CACHED_TARGETS
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.UdpError
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.Opened
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What opening a second socket's link made. */
@OptIn(InternalDatagramLoopApi::class)
internal sealed interface BesideLink {
    class Made(
        val opened: Opened.Link,
        val local: PathKey,
    ) : BesideLink

    class Refused(
        val thrown: Thrown,
    ) : BesideLink

    data object Unpinnable : BesideLink

    /** A socket that reports no internet address cannot carry a path. */
    data object Unsupported : BesideLink
}

/** A link of this io, and the ticket its socket goes by. */
@OptIn(InternalDatagramLoopApi::class)
private class Held(
    val opened: Opened.Link,
    val ticket: SocketTicket,
)

/** The links of one socket: the carrying one, and the second beside it while a client moves, or the one a landed move left. */
@OptIn(InternalDatagramLoopApi::class)
private class Links(
    val carrying: Held,
    val second: Second,
)

private sealed interface Second {
    data object None : Second

    /** Being probed: read, and written best effort. */
    class Open(
        val held: Held,
    ) : Second

    /** Read, never written: a datagram for [held]'s ticket goes nowhere. */
    class Left(
        val held: Held,
    ) : Second
}

/**
 * QUIC's [DatagramBatchIo] over [DatagramLink]s: one link per socket, so the carrying socket and the one a move opens beside
 * it are two links, reached through the one datagram seam every other protocol uses.
 *
 * It copies nothing. A send names the batch's own block and the datagram's place in it; a receive lends the link one of the
 * loop's receive buffers as a one-slot block, so the datagram lands where QUIC reads it. One datagram per call means one link
 * call per datagram.
 *
 * What it does not do: a server's sibling sockets (a server's listener is not on a link): a datagram addressed to a
 * socket this io does not hold is taken and goes nowhere, as the interface says.
 *
 * Sends from several lanes at once are serialized here: a link is used by one thread at a time, and the lanes of one socket are not.
 */
@LoopOnly
@OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, ExperimentalAtomicApi::class)
internal class LinkBatchIo(
    first: Opened.Link,
    /** Opens the link of a second socket beside the carrying one: bound to the address, on a port of its own, pinned as asked. */
    private val besides: (carrying: Opened.Link, bind: PathKey, pin: SocketPin) -> BesideLink,
    /** Whether the socket under a link is still open: the platform reads its channel or its descriptor. */
    private val probing: (DatagramLink) -> SocketProbe,
    /** The one address an unconnected socket speaks to: named on every send, and the only one whose datagrams are kept. Null for a connected socket. */
    private val unconnectedTo: PathKey? = null,
    private val maxCachedPeers: Int = MAX_CACHED_TARGETS,
) : DatagramBatchIo {
    override val capability: BatchCapability get() = if (sendAtOnce > 1) BatchCapability.Multi(sendAtOnce) else BatchCapability.OneByOne

    private val links = AtomicReference(Links(Held(first, SocketTicket.FIRST), Second.None))

    /** Held for the length of one send call: a lane's send and the loop's are never at the link at once. */
    private val sending = AtomicInt(0)
    private val sendRecords = OneRecord()
    private val runRecords = RunRecords()

    /** The most datagrams one send call carries: what the first link says its sends can. */
    private val sendAtOnce: Int =
        when (val send = first.link.capability.send) {
            is SendBatching.OneByOne -> 1
            is SendBatching.Multi -> maxOf(1, send.maxDatagrams)
            is SendBatching.Segmented -> maxOf(1, send.maxDatagrams)
        }
    private val slot = OneSlot()
    private val peers = HashMap<PathKey, PeerKey>()
    private val paths = HashMap<PeerKey, PathKey>()

    /** Where the carrying socket is bound now. */
    fun carryingLocal(): PathKey =
        links
            .load()
            .carrying.opened.local
            .toPathKey()

    /** What the poller watches for the carrying socket now. */
    fun carryingWaits(): LinkWaits =
        links
            .load()
            .carrying.opened.link.waits

    /** What the poller watches for the second socket, once one is open or left; the carrying socket's otherwise. */
    fun secondWaits(): LinkWaits =
        when (val second = links.load().second) {
            is Second.Open -> second.held.opened.link.waits
            is Second.Left -> second.held.opened.link.waits
            is Second.None -> carryingWaits()
        }

    override fun send(batch: SendBatch): SendBatchResult {
        while (!sending.compareAndSet(0, 1)) Unit
        try {
            return sendHeld(batch)
        } finally {
            sending.store(0)
        }
    }

    private fun sendHeld(batch: SendBatch): SendBatchResult {
        val now = links.load()
        var n = 0
        while (n < batch.pending) {
            val ticket = batch.socketOf(n)
            if (ticket != now.carrying.ticket) {
                // The second socket is best effort, one datagram at a time: what it refuses is dropped.
                sendRecords.set(batch.storage.owner, batch.offsetOf(n), batch.lengthOf(n), targetOf(batch, n))
                sendBeside(now.second, ticket)
                n++
                continue
            }
            val run = minOf(batch.runFrom(n), sendAtOnce)
            val link = now.carrying.opened.link
            runRecords.set(batch, n, run)
            val took =
                when (val result = link.send(runRecords)) {
                    is SendResult.Refused -> return SendBatchResult.Partial(n, errorOf(result.refusal, now))
                    is SendResult.Took -> result.count
                }
            val consumed = minOf(took, runRecords.blockedAt)
            if (consumed < run) {
                val at = n + consumed
                return when (val stop = runRecords.blocked) {
                    // A full interface queue: QUIC's own policy for ENOBUFS (a datagram of its own that is dropped and retransmitted) applies.
                    RecordOutcome.NoBuffers -> SendBatchResult.Partial(at, UdpError.NoBufferSpace)
                    // A link that took fewer than it was given without saying why has no room now.
                    else -> SendBatchResult.Partial(at, UdpError.WouldBlock)
                }
            }
            // A peer's refusal of a record that was not the last is a lost datagram; QUIC retransmits it. The last one is told, as a single send's is.
            if (runRecords.refusedAt == run - 1) return SendBatchResult.Partial(n + run - 1, udpErrorOf(runRecords.refusal.reason))
            n += run
        }
        return SendBatchResult.AllTaken
    }

    private fun targetOf(
        batch: SendBatch,
        n: Int,
    ): PeerKey =
        when (val to = batch.targetOf(n)) {
            is SendTarget.ConnectedPeer -> if (unconnectedTo == null) PeerKey.Unknown else peerOf(unconnectedTo)
            is SendTarget.ServerReply -> peerOf(to.to)
        }

    /** A run of one batch's datagrams, one record each, as the link reads them; settled in order, the first that did not go is [stopped]. */
    private inner class RunRecords : SendRecords {
        private lateinit var batch: SendBatch
        private var from = 0
        override var count = 0
            private set
        override val memory: PlatformBuffer get() = batch.storage.owner

        /** The first record settled as one that waits (the run stops there), or [count] when none did. */
        var blockedAt = 0
            private set
        var blocked: RecordOutcome = RecordOutcome.Sent
            private set

        /** The last record a peer refused, or -1. */
        var refusedAt = -1
            private set
        var refusal: RecordOutcome.Refused = NO_REFUSAL
            private set

        fun set(
            batch: SendBatch,
            from: Int,
            count: Int,
        ) {
            this.batch = batch
            this.from = from
            this.count = count
            blockedAt = count
            blocked = RecordOutcome.Sent
            refusedAt = -1
        }

        override fun offset(index: Int): Int = batch.offsetOf(from + index)

        override fun length(index: Int): Int = batch.lengthOf(from + index)

        override fun segmentSize(index: Int): Int = batch.lengthOf(from + index)

        override fun target(index: Int): PeerKey = targetOf(batch, from + index)

        override fun source(index: Int): PeerKey = PeerKey.Unknown

        override fun mark(index: Int): EcnMark = EcnMark.NotEct

        override fun settle(
            index: Int,
            outcome: RecordOutcome,
        ) {
            when (outcome) {
                RecordOutcome.Sent -> Unit
                RecordOutcome.WouldBlock, RecordOutcome.NoBuffers ->
                    if (blockedAt == count) {
                        blockedAt = index
                        blocked = outcome
                    }
                is RecordOutcome.Refused -> {
                    refusedAt = index
                    refusal = outcome
                }
            }
        }
    }

    /** The datagram in the send record, for the second socket [ticket] names, if it is open: best effort, so what it refuses is dropped. */
    private fun sendBeside(
        second: Second,
        ticket: SocketTicket,
    ) {
        when (second) {
            is Second.Open ->
                if (second.held.ticket == ticket) {
                    second.held.opened.link
                        .send(sendRecords)
                }
            // A left socket is read, never written; a ticket nothing holds goes nowhere.
            is Second.Left, is Second.None -> Unit
        }
    }

    /** A refusal of the carrying link, or the swap's: a send that read the links before a promotion and met the old one closed. */
    private fun errorOf(
        refusal: DatagramRefusal,
        used: Links,
    ): UdpError = if (links.load() !== used) UdpError.Replaced else udpErrorOf(refusal)

    override fun receive(into: ReceiveBatch): ReceiveBatchResult =
        receiveFrom(
            links
                .load()
                .carrying.opened.link,
            into,
            ReadFailure.Reported,
        )

    override fun receiveSecond(into: ReceiveBatch): ReceiveBatchResult =
        when (val second = links.load().second) {
            is Second.Open -> receiveFrom(second.held.opened.link, into, ReadFailure.ReadAsNothing)
            is Second.Left -> receiveFrom(second.held.opened.link, into, ReadFailure.ReadAsNothing)
            is Second.None -> ReceiveBatchResult.Nothing
        }

    private fun receiveFrom(
        link: DatagramLink,
        into: ReceiveBatch,
        refusal: ReadFailure,
    ): ReceiveBatchResult {
        var got = 0
        var cut = 0
        val size = into.limits.maxDatagramSize
        while (got + cut < into.limits.maxDatagrams) {
            val buffer = into.take()
            if (buffer !is ReceiveBuffer) break
            slot.lend(buffer.bytes.owner, size)
            val result = link.receive(slot)
            if (result is ReceiveResult.Refused) {
                into.giveBack(buffer)
                return when {
                    got > 0 -> ReceiveBatchResult.Got
                    refusal == ReadFailure.ReadAsNothing -> ReceiveBatchResult.Nothing
                    else -> ReceiveBatchResult.Failed(udpErrorOf(result.refusal))
                }
            }
            if (slot.truncated > 0) {
                into.giveBack(buffer)
                repeat(slot.truncated) { into.truncated() }
                cut += slot.truncated
                continue
            }
            if (!slot.filled) {
                into.giveBack(buffer)
                break
            }
            val from = pathOf(slot.peer)
            if (unconnectedTo != null && from != unconnectedTo) {
                // What a connected socket's kernel would have filtered out.
                into.giveBack(buffer)
                continue
            }
            into.received(buffer, slot.length, from, ArrivedOn.Unreported)
            got++
        }
        return if (got + cut > 0) ReceiveBatchResult.Got else ReceiveBatchResult.Nothing
    }

    override fun probe(): SocketProbe =
        probing(
            links
                .load()
                .carrying.opened.link,
        )

    override fun openBeside(
        bind: PathKey,
        ticket: SocketTicket,
        pin: SocketPin,
    ): Beside {
        closeSecond()
        val was = links.load()
        return when (val made = besides(was.carrying.opened, bind, pin)) {
            is BesideLink.Made -> {
                links.store(Links(was.carrying, Second.Open(Held(made.opened, ticket))))
                Beside.Opened(made.local)
            }
            is BesideLink.Refused -> Beside.Refused(made.thrown)
            is BesideLink.Unpinnable -> Beside.Unpinnable
            is BesideLink.Unsupported -> Beside.Unsupported
        }
    }

    /**
     * The second socket carries, and the old one is left, read until [closeSecond]. A send that read the links before this
     * store may still complete on the old one, as it would have a moment earlier; none that reads them after does.
     */
    override fun promote() {
        val was = links.load()
        val second =
            when (val now = was.second) {
                is Second.Open -> now
                is Second.Left, is Second.None -> return
            }
        links.store(Links(second.held, Second.Left(was.carrying)))
    }

    override fun closeSecond() {
        val was = links.load()
        val held =
            when (val second = was.second) {
                is Second.Open -> second.held
                is Second.Left -> second.held
                is Second.None -> return
            }
        links.store(Links(was.carrying, Second.None))
        held.opened.link.close()
    }

    override fun close(): SocketClosed {
        closeSecond()
        links
            .load()
            .carrying.opened.link
            .close()
        return SocketClosed
    }

    private fun peerOf(path: PathKey): PeerKey {
        val known = peers[path]
        if (known != null) return known
        if (peers.size >= maxCachedPeers) peers.clear()
        return path.toPeerKey().also { peers[path] = it }
    }

    private fun pathOf(peer: PeerKey): PathKey {
        val known = paths[peer]
        if (known != null) return known
        if (paths.size >= maxCachedPeers) paths.clear()
        return peer.toPathKey().also { paths[peer] = it }
    }
}

private val NO_REFUSAL = RecordOutcome.Refused(DatagramRefusal.PortUnreachable)

/** What a receive makes of a link's refusal: the carrying socket's is reported, a probe's is read as nothing waiting. */
private enum class ReadFailure { Reported, ReadAsNothing }

/** The one datagram of a send call, as the link reads records. */
@OptIn(InternalIoApi::class)
private class OneRecord : SendRecords {
    override val count = 1
    override lateinit var memory: PlatformBuffer
        private set
    private var at = 0
    private var size = 0
    private var to: PeerKey = PeerKey.Unknown

    /** What the link settled the record as. */
    var outcome: RecordOutcome = RecordOutcome.WouldBlock
        private set

    fun set(
        memory: PlatformBuffer,
        offset: Int,
        length: Int,
        target: PeerKey,
    ) {
        this.memory = memory
        at = offset
        size = length
        to = target
        outcome = RecordOutcome.WouldBlock
    }

    override fun offset(index: Int): Int = at

    override fun length(index: Int): Int = size

    override fun segmentSize(index: Int): Int = size

    override fun target(index: Int): PeerKey = to

    override fun source(index: Int): PeerKey = PeerKey.Unknown

    override fun mark(index: Int): EcnMark = EcnMark.NotEct

    override fun settle(
        index: Int,
        outcome: RecordOutcome,
    ) {
        this.outcome = outcome
    }
}

/** One of the loop's receive buffers as a one-slot block: the datagram lands in it and is read from it. */
@OptIn(InternalIoApi::class)
private class OneSlot : ReceiveRecords {
    override val capacity = 1
    override var slotBytes = 0
        private set
    override lateinit var memory: PlatformBuffer
        private set

    var filled = false
        private set
    var length = 0
        private set
    var peer: PeerKey = PeerKey.Unknown
        private set
    var truncated = 0
        private set

    fun lend(
        buffer: PlatformBuffer,
        slot: Int,
    ) {
        memory = buffer
        slotBytes = slot
        filled = false
        truncated = 0
    }

    override fun truncated() {
        truncated++
    }

    override fun fill(
        index: Int,
        offset: Int,
        length: Int,
        peer: PeerKey,
        arrivedOn: PeerKey,
        mark: EcnMark,
        arrival: KernelArrival,
        hopLimit: ArrivedHopLimit,
    ) {
        filled = true
        this.length = length
        this.peer = peer
    }
}

/** The core's name for what a link refused. */
@OptIn(InternalIoApi::class)
internal fun udpErrorOf(refusal: DatagramRefusal): UdpError =
    when (refusal) {
        DatagramRefusal.PortUnreachable -> UdpError.PortUnreachable
        DatagramRefusal.NoRoute.Host -> UdpError.HostUnreachable
        DatagramRefusal.NoRoute.Network -> UdpError.NetworkUnreachable
        is DatagramRefusal.TooLarge -> UdpError.MessageTooLarge
        DatagramRefusal.NotPermitted -> UdpError.PermissionDenied
        DatagramRefusal.WouldBlock -> UdpError.WouldBlock
        DatagramRefusal.NoBuffers -> UdpError.NoBufferSpace
        DatagramRefusal.Closed -> UdpError.SocketClosed
        is DatagramRefusal.Address,
        is DatagramRefusal.Pin,
        is DatagramRefusal.Descriptors,
        is DatagramRefusal.CallRefused,
        DatagramRefusal.Unsupported,
        DatagramRefusal.Invalid,
        DatagramRefusal.OutOfMemory,
        DatagramRefusal.Io,
        DatagramRefusal.IoUringUnavailable,
        is DatagramRefusal.Os,
        is DatagramRefusal.Platform,
        -> UdpError.Unnamed(Thrown(IllegalStateException("the link refused: $refusal")))
    }
