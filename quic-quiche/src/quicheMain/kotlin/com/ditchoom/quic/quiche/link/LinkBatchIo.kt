package com.ditchoom.quic.quiche.link

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.ReplySource
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.udp.ArrivedOn
import com.ditchoom.quic.quiche.core.udp.BatchCapability
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.Gro
import com.ditchoom.quic.quiche.core.udp.Gso
import com.ditchoom.quic.quiche.core.udp.MAX_CACHED_TARGETS
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.UdpError
import com.ditchoom.quic.quiche.isSameEnd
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

    /** The platform is still making the link: [waits] says that [settle] has news, which is this again until it settled. */
    interface Arriving : BesideLink {
        val waits: LinkWaits

        fun settle(): BesideLink

        /** Gives the link up before it settled. */
        fun abandon()
    }

    data object Unpinnable : BesideLink

    /** A socket that reports no internet address cannot carry a path. */
    data object Unsupported : BesideLink
}

/** A link of this io, and the ticket its socket goes by. */
@OptIn(InternalDatagramLoopApi::class, ExperimentalAtomicApi::class)
private class Held(
    val opened: Opened.Link,
    val ticket: SocketTicket,
    /** The endpoint's tally of open sockets: this socket is counted in it from its opening to its close. */
    private val ledger: LinkLedger,
) {
    /** Whether the socket under [opened] is still to close: once closed it is counted gone, however many times a close is asked. */
    private sealed interface Life {
        data object Open : Life

        data object Closed : Life
    }

    private val life = AtomicReference<Life>(Life.Open)

    init {
        ledger.opened()
    }

    /** Closes the link once and counts it gone in its ledger after its descriptor is closed. */
    fun close() {
        if (life.compareAndSet(Life.Open, Life.Closed)) {
            try {
                opened.link.close()
            } finally {
                ledger.closed()
            }
        }
    }
}

/** The links of one socket: the carrying one, and the second beside it while a client moves, or the one a landed move left. */
@OptIn(InternalDatagramLoopApi::class)
private class Links(
    val carrying: Held,
    val second: Second,
)

private sealed interface Second {
    data object None : Second

    /** The platform is still making its link: nothing is read or written yet. */
    class Arriving(
        val making: BesideLink.Arriving,
        val ticket: SocketTicket,
    ) : Second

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
 * It copies nothing. A send names the batch's own block and the datagram's place in it. A receive lends the link the link's own
 * [ReceiveSlab], a block of equal slots, and the datagrams a call filled are handed up as slices of it ([ReceiveBatch.receivedInPlace]),
 * so they land where QUIC reads them; a link that reads several datagrams per call (`recvmmsg`) fills several slots in one call, and
 * one that coalesces (`UDP_GRO`) has already cut each message into its datagrams, one per slot. A run of datagrams leaves in one link
 * send; where the link cuts them in the kernel ([SendBatching.Segmented], `UDP_SEGMENT`) each record names the size of the group it
 * belongs to: the equal-size datagrams, then one shorter, the rule of the direct path's native send.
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
    /** The loop's receive slab, shared by every link of the loop and by the second socket beside this one (one reads at a time). */
    private val slab: ReceiveSlab,
    /** The one address an unconnected socket speaks to: named on every send, and the only one whose datagrams are kept. Null for a connected socket. */
    private val unconnectedTo: PathKey? = null,
    private val maxCachedPeers: Int = MAX_CACHED_TARGETS,
    /** How many different senders the socket hears: [ReceiveKeys.ONE] for a socket connected to its peer. */
    senders: Int = ReceiveKeys.MANY,
    /** What a link that calls back wakes the loop with, from any thread; a link the poller watches never calls it. */
    private val wake: () -> Unit = {},
    /** The endpoint's tally of open sockets: every link of this io, the carrying one and the one beside it, is counted in it. */
    private val ledger: LinkLedger,
) : DatagramBatchIo {
    override val capability: BatchCapability get() =
        capabilityOf(
            links
                .load()
                .carrying.opened.link.capability,
        )

    private val links = AtomicReference(Links(Held(first, SocketTicket.FIRST, ledger), Second.None))

    init {
        hearsThrough(first.link)
    }

    /** Held for the length of one send call: a lane's send and the loop's are never at the link at once. */
    private val sending = AtomicInt(0)
    private val sendRecords = OneRecord()

    /** The most datagrams one send call carries: what the first link says its sends can. */
    private val sendAtOnce: Int =
        when (val send = first.link.capability.send) {
            is SendBatching.OneByOne -> 1
            is SendBatching.Multi -> maxOf(1, send.maxDatagrams)
            is SendBatching.Segmented -> maxOf(1, send.maxDatagrams)
        }
    private val runRecords = RunRecords(sendAtOnce)
    private val receiving =
        SlabRecords(
            slab,
            when (val receive = first.link.capability.receive) {
                is ReceiveBatching.OneByOne -> 1
                is ReceiveBatching.Multi -> receive.max
                is ReceiveBatching.Coalesced -> receive.max
            }.coerceIn(1, slab.slots),
            senders,
        )
    private val peers = HashMap<PathKey, PeerKey>()
    private val paths = HashMap<PeerKey, PathKey>()
    private var lastArrived: Arrived = Arrived.Nowhere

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
            is Second.Arriving, is Second.None -> carryingWaits()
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
                sendRecords.set(batch.storage.owner, batch.offsetOf(n), batch.lengthOf(n), targetOf(batch, n), sourceOf(batch, n))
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

    /** The address a reply is to leave from, when quiche named one for it: the socket's own choice otherwise. */
    private fun sourceOf(
        batch: SendBatch,
        n: Int,
    ): PeerKey =
        when (val to = batch.targetOf(n)) {
            is SendTarget.ConnectedPeer -> PeerKey.Unknown
            is SendTarget.ServerReply ->
                when (val from = to.from) {
                    is ReplySource.Recorded -> peerOf(from.key)
                    is ReplySource.Undecodable -> PeerKey.Unknown
                }
        }

    /** A run of one batch's datagrams, one record each, as the link reads them; settled in order, the first that did not go is [stopped]. */
    private inner class RunRecords(
        room: Int,
    ) : SendRecords {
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

        /** The size each record's group is cut at, when the link cuts them ([cutting] is more than one): the group's first datagram's length. */
        private val segments = IntArray(room)

        /** How many datagrams one group holds at most, as the carrying link says: one where it cuts none. */
        private var cutting = 1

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
            cutting =
                segmentsPerGroup(
                    links
                        .load()
                        .carrying.opened.link.capability.send,
                )
            groupsOf(batch, from, count)
            blockedAt = count
            blocked = RecordOutcome.Sent
            refusedAt = -1
        }

        override fun offset(index: Int): Int = batch.offsetOf(from + index)

        override fun length(index: Int): Int = batch.lengthOf(from + index)

        override fun segmentSize(index: Int): Int = segments[index]

        /**
         * The rule of the direct path's native send, which the link's own call applies to the run it is handed: consecutive datagrams to
         * one target form a group of at most [cutting], all of one length but the last, which may be shorter and ends the group, and a
         * group's bytes stay within the kernel's limit.
         */
        private fun groupsOf(
            batch: SendBatch,
            from: Int,
            count: Int,
        ) {
            var size = 0
            var members = 0
            var open = false
            for (i in 0 until count) {
                val length = batch.lengthOf(from + i)
                val joins =
                    open &&
                        members < cutting &&
                        length <= size &&
                        (members + 1).toLong() * size <= GSO_MAX_BYTES &&
                        targetOf(batch, from + i) == targetOf(batch, from + i - 1) &&
                        sourceOf(batch, from + i) == sourceOf(batch, from + i - 1)
                if (joins) {
                    members++
                    open = length == size
                } else {
                    size = length
                    members = 1
                    open = cutting > 1
                }
                segments[i] = size
            }
        }

        override fun target(index: Int): PeerKey = targetOf(batch, from + index)

        override fun source(index: Int): PeerKey = sourceOf(batch, from + index)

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
            is Second.Arriving, is Second.Left, is Second.None -> Unit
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
            is Second.Open -> receiveBeside(second.held.opened.link, into)
            is Second.Left -> receiveBeside(second.held.opened.link, into)
            is Second.Arriving, is Second.None -> ReceiveBatchResult.Nothing
        }

    /** What a second socket's refusal says of its path is for the timers; one that says it is closed has ended, once it is read empty. */
    private fun receiveBeside(
        link: DatagramLink,
        into: ReceiveBatch,
    ): ReceiveBatchResult {
        val read = receiveFrom(link, into, ReadFailure.ReadAsNothing)
        return if (read is ReceiveBatchResult.Nothing && probing(link) == SocketProbe.Closed) {
            ReceiveBatchResult.Failed(UdpError.SocketClosed)
        } else {
            read
        }
    }

    private fun receiveFrom(
        link: DatagramLink,
        into: ReceiveBatch,
        refusal: ReadFailure,
    ): ReceiveBatchResult {
        // The loop delivers and releases a read before it makes the next, so the slab is free; a batch still holding one
        // read's datagrams would be overwritten by the next.
        if (into.count != 0) throw BatchNotEmpty(into.count)
        val room = minOf(receiving.maxRecords, into.limits.maxDatagrams)
        receiving.begin(room)
        val result = link.receive(receiving)
        val backlog =
            when (result) {
                is ReceiveResult.Refused ->
                    return if (refusal == ReadFailure.ReadAsNothing) {
                        ReceiveBatchResult.Nothing
                    } else {
                        ReceiveBatchResult.Failed(udpErrorOf(result.refusal))
                    }
                is ReceiveResult.Empty -> BacklogHeld.None
                // A closed port is a hint for whoever dials it (the address race of a connect); it ends nothing. No route is for the timers.
                is ReceiveResult.PeerRefused ->
                    if (refusal == ReadFailure.Reported && result.why == DatagramRefusal.PeerRefusal.Unreachable.Port) {
                        return ReceiveBatchResult.Failed(UdpError.PortUnreachable)
                    } else {
                        BacklogHeld.None
                    }
                is ReceiveResult.Got -> BacklogHeld.None
                is ReceiveResult.Backlog -> BacklogHeld.Some
            }
        repeat(receiving.truncated) { into.truncated() }
        for (i in 0 until receiving.filled) {
            val from = pathOf(receiving.peerOf(i))
            if (unconnectedTo != null && !from.isSameEnd(unconnectedTo)) {
                // What a connected socket's kernel would have filtered out.
                continue
            }
            into.receivedInPlace(slab.sliceAt(receiving.slotOf(i)), receiving.lengthOf(i), from, arrivedPathOf(receiving.arrivedOf(i)))
        }
        val read = receiving.filled + receiving.truncated
        return when {
            read == 0 -> ReceiveBatchResult.Nothing
            // Whole messages the link holds back wait where the poller cannot see them: read again before sleeping.
            backlog == BacklogHeld.Some -> ReceiveBatchResult.GotWithBacklog
            // A read that stopped short of the room it had found the socket empty (the poller is level-triggered).
            read < room -> ReceiveBatchResult.GotLast
            else -> ReceiveBatchResult.Got
        }
    }

    /** A link that calls back wakes this io's loop: the poller has no descriptor of it to watch. */
    private fun hearsThrough(link: DatagramLink) = hearsThrough(link.waits)

    private fun hearsThrough(waits: LinkWaits) {
        when (waits) {
            is LinkWaits.Callbacks -> waits.wake.install(wake)
            is LinkWaits.Readiness, is LinkWaits.Channel, is LinkWaits.Completions -> Unit
        }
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
        val made = besides(links.load().carrying.opened, bind, pin)
        // It may settle before the loop hears of it: heard first, then looked at.
        if (made is BesideLink.Arriving) hearsThrough(made.waits)
        return seated(if (made is BesideLink.Arriving) made.settle() else made, ticket)
    }

    override fun settleBeside(): Beside =
        when (val second = links.load().second) {
            is Second.Arriving -> {
                val made = second.making.settle()
                if (made === second.making) Beside.Arriving else seated(made, second.ticket)
            }
            is Second.Open, is Second.Left, is Second.None -> Beside.Unsupported
        }

    /** The second link as [made] says it stands now, held under [ticket]. */
    private fun seated(
        made: BesideLink,
        ticket: SocketTicket,
    ): Beside {
        val carrying = links.load().carrying
        val (second, answer) =
            when (made) {
                is BesideLink.Made -> {
                    hearsThrough(made.opened.link)
                    Second.Open(Held(made.opened, ticket, ledger)) to Beside.Opened(made.local)
                }
                is BesideLink.Arriving -> Second.Arriving(made, ticket) to Beside.Arriving
                is BesideLink.Refused -> Second.None to Beside.Refused(made.thrown)
                is BesideLink.Unpinnable -> Second.None to Beside.Unpinnable
                is BesideLink.Unsupported -> Second.None to Beside.Unsupported
            }
        links.store(Links(carrying, second))
        return answer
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
                is Second.Arriving, is Second.Left, is Second.None -> return
            }
        links.store(Links(second.held, Second.Left(was.carrying)))
    }

    override fun closeSecond() {
        val was = links.load()
        if (was.second is Second.None) return
        links.store(Links(was.carrying, Second.None))
        when (val second = was.second) {
            is Second.Arriving -> second.making.abandon()
            is Second.Open -> second.held.close()
            is Second.Left -> second.held.close()
            is Second.None -> Unit
        }
    }

    override fun close(): SocketClosed {
        closeSecond()
        links.load().carrying.close()
        return SocketClosed
    }

    private fun peerOf(path: PathKey): PeerKey {
        val known = peers[path]
        if (known != null) return known
        if (peers.size >= maxCachedPeers) peers.clear()
        return path.toPeerKey().also { peers[path] = it }
    }

    /**
     * Where a datagram was sent to, as the core names it, when the link tells (a wildcard socket does, so a reply leaves from the address its
     * peer dialled). A run of datagrams to one address shares one value: nothing is made per datagram.
     */
    private fun arrivedPathOf(arrived: PeerKey): ArrivedOn {
        if (arrived.family == PeerFamily.Unknown) return ArrivedOn.Unreported
        val last = lastArrived
        if (last is Arrived.At && last.key == arrived) return last.on
        val on = ArrivedOn.At(arrived.toPathKey())
        lastArrived = Arrived.At(arrived, on)
        return on
    }

    private fun pathOf(peer: PeerKey): PathKey {
        val known = paths[peer]
        if (known != null) return known
        if (paths.size >= maxCachedPeers) paths.clear()
        return peer.toPathKey().also { paths[peer] = it }
    }
}

/** How many datagrams the kernel cuts one record's group into at most: one where the link's sends are not segmented. */
private fun segmentsPerGroup(send: SendBatching): Int =
    when (send) {
        is SendBatching.Segmented -> maxOf(1, send.maxSegments)
        is SendBatching.Multi, is SendBatching.OneByOne -> 1
    }

/** What the core reports of a link: the capability the link's own call reports, on the core's names. */
private fun capabilityOf(link: LinkCapability): BatchCapability {
    val gro = if (link.receive is ReceiveBatching.Coalesced) Gro.On else Gro.Off
    return when (val send = link.send) {
        is SendBatching.Segmented -> BatchCapability.Segmented(maxOf(1, send.maxDatagrams), Gso.On(maxOf(1, send.maxSegments)), gro)
        is SendBatching.Multi ->
            if (gro == Gro.On) {
                BatchCapability.Segmented(maxOf(1, send.maxDatagrams), Gso.Off, gro)
            } else {
                BatchCapability.Multi(maxOf(1, send.maxDatagrams))
            }
        is SendBatching.OneByOne -> BatchCapability.OneByOne
    }
}

/** `QN_GSO_MAX_BYTES`: the most bytes one segmented message carries. */
private const val GSO_MAX_BYTES = 65_000

private val NO_REFUSAL = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Port)

/** The last address a datagram was sent to, with the core's value for it. */
private sealed interface Arrived {
    data object Nowhere : Arrived

    class At(
        val key: PeerKey,
        val on: ArrivedOn.At,
    ) : Arrived
}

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
    private var leavingFrom: PeerKey = PeerKey.Unknown

    /** What the link settled the record as. */
    var outcome: RecordOutcome = RecordOutcome.WouldBlock
        private set

    fun set(
        memory: PlatformBuffer,
        offset: Int,
        length: Int,
        target: PeerKey,
        from: PeerKey,
    ) {
        this.memory = memory
        at = offset
        size = length
        to = target
        leavingFrom = from
        outcome = RecordOutcome.WouldBlock
    }

    override fun offset(index: Int): Int = at

    override fun length(index: Int): Int = size

    override fun segmentSize(index: Int): Int = size

    override fun target(index: Int): PeerKey = to

    override fun source(index: Int): PeerKey = leavingFrom

    override fun settle(
        index: Int,
        outcome: RecordOutcome,
    ) {
        this.outcome = outcome
    }
}

/**
 * The core's name for what a link refused. By the vocabulary's parents, so a leaf it gains later is named as its parent is; of the ways that
 * are missing, "no route to the host" keeps the name QUIC has for it.
 */
@OptIn(InternalIoApi::class)
internal fun udpErrorOf(refusal: DatagramRefusal): UdpError =
    when (refusal) {
        is DatagramRefusal.PeerRefusal.Unreachable.NobodyListens -> UdpError.PortUnreachable
        DatagramRefusal.PeerRefusal.Unreachable.Host, is DatagramRefusal.PeerRefusal.Unreachable.Rejected -> UdpError.HostUnreachable
        is DatagramRefusal.PeerRefusal.Unreachable.NoRoute, DatagramRefusal.LinkRefusal.NetworkGone -> UdpError.NetworkUnreachable
        is DatagramRefusal.PeerRefusal.TooLarge -> UdpError.MessageTooLarge
        DatagramRefusal.PeerRefusal.NotPermitted -> UdpError.PermissionDenied
        is DatagramRefusal.NotNow.UntilReady -> UdpError.WouldBlock
        DatagramRefusal.NotNow.NoBuffers -> UdpError.NoBufferSpace
        // A socket the system took back does not come back: it is the socket's end, as a closed one is. A client that moves on its own is given
        // another socket and lives on; any other connection ends with it (OnSocketLoss).
        DatagramRefusal.LinkRefusal.Closed, is DatagramRefusal.LinkRefusal.Broken.Taken -> UdpError.SocketClosed
        is DatagramRefusal.NotNow.UntilLater,
        DatagramRefusal.PeerRefusal.NoSuchEnd,
        is DatagramRefusal.LinkRefusal.Layer,
        is DatagramRefusal.PeerRefusal.SendFailed,
        is DatagramRefusal.OpenRefusal,
        -> UdpError.Unnamed(Thrown(LinkRefused(refusal)))
    }

/** Whether the link holds whole messages back after a read. */
private enum class BacklogHeld { None, Some }
