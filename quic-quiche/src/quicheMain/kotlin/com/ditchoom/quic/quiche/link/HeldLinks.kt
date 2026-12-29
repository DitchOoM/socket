@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.quic.quiche.link

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.PeerKeys
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.HeardKeys
import com.ditchoom.quic.quiche.core.udp.LeftWrites
import com.ditchoom.quic.quiche.core.udp.ReadRoom
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.answersAnEarlierOne
import com.ditchoom.transport.network.SendRule
import com.ditchoom.transport.network.Sends
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A link, the address its socket is bound to, and whether it goes on sending: one that may not go around a VPN stops while there is one. */
internal class BoundLink(
    val link: DatagramLink,
    val local: PeerKey,
    private val sends: SendRule,
) {
    /** Whether what would leave by it now is dropped. */
    fun isHeld(): Boolean = sends.now() == Sends.Held
}

/** What opening a link beside the carrying one made. */
internal sealed interface BesideLink {
    /** [bound] is open; [source] is the address its datagrams leave from. */
    class Made(
        val bound: BoundLink,
        val source: PeerKey,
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
@OptIn(ExperimentalAtomicApi::class)
private class Held(
    val bound: BoundLink,
    val ticket: SocketTicket,
    /** The endpoint's tally of open sockets: this socket is counted in it from its opening to its close. */
    private val ledger: LinkLedger,
) {
    /** Whether the socket under [bound] is still to close: once closed it is counted gone, however many times a close is asked. */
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
                val _ = bound.link.close()
            } finally {
                ledger.closed()
            }
        }
    }
}

/** What an endpoint holds now: its carrying link, and those beside it, oldest first. Never changed, only replaced. */
private class Links(
    val carrying: Held,
    val beside: Array<Alongside>,
) {
    /** These with [now] in the place of the one its ticket names, or added. */
    fun with(now: Alongside): Links {
        val others = beside.filter { it.ticket != now.ticket }
        return Links(carrying, (others + now).toTypedArray())
    }

    fun without(ticket: SocketTicket): Links = Links(carrying, beside.filter { it.ticket != ticket }.toTypedArray())
}

/** A link that does not carry. */
private sealed interface Alongside {
    val ticket: SocketTicket

    /** The platform is still making it: nothing is read or written yet. */
    class Arriving(
        val making: BesideLink.Arriving,
        override val ticket: SocketTicket,
    ) : Alongside

    /** One whose socket is open. */
    sealed interface Read : Alongside {
        val held: Held
        override val ticket: SocketTicket get() = held.ticket
    }

    /** Being probed, or its path stays open: read, and written best effort. */
    class Open(
        override val held: Held,
    ) : Read

    /** Read, never written: a datagram for its ticket goes nowhere. */
    class Left(
        override val held: Held,
    ) : Read
}

/**
 * An endpoint's links, each one socket of its own: an engine's, or a caller's lent channel's.
 *
 * It copies nothing. A send hands a link the [SendBatch] itself, so it reads the datagrams where quiche wrote them; a receive hands it the
 * loop's own [ReceiveBatch], so datagrams land where quiche reads them. A run of datagrams leaves in one link send, and where the link cuts
 * them in the kernel ([SendBatching.Segmented], `UDP_SEGMENT`) the batch names the group each belongs to.
 *
 * Sends from several lanes at once are serialized here: a link is used by one thread at a time, and the lanes of one socket are not.
 */
@LoopOnly
@OptIn(InternalIoApi::class, ExperimentalAtomicApi::class)
internal class HeldLinks(
    first: BoundLink,
    /** The endpoint's tally of open sockets: every link held here is counted in it. */
    private val ledger: LinkLedger,
    /** Whether the socket under a link is still open: the platform reads its channel or its descriptor. */
    private val probing: (DatagramLink) -> SocketProbe,
    /** Opens a link beside the carrying one: bound to the address, on a port of its own, pinned as asked. */
    private val besides: (bind: PeerKey, pin: SocketPin) -> BesideLink = { _, _ -> BesideLink.Unsupported },
    /** The one address an unconnected socket speaks to: named on every send, and the only one whose datagrams are kept. [PeerKey.Unknown] for a connected socket. */
    private val unconnectedTo: PeerKey = PeerKey.Unknown,
    /** How many different senders the socket hears: [HeardKeys.ONE] for a socket connected to its peer. */
    senders: Int = HeardKeys.MANY,
    /** What a link that calls back wakes the loop with, from any thread; a link the poller watches never calls it. */
    private val wake: () -> Unit = {},
    /** Runs once the endpoint joined its loop: a link that waits to run until then starts now. */
    private val onPlaced: () -> Unit = {},
) : EndpointLinks {
    private val links = AtomicReference(Links(Held(first, SocketTicket.FIRST, ledger), emptyArray()))

    init {
        hearsThrough(first.link)
    }

    /** Held for the length of one send call: a lane's send and the loop's are never at the link at once. */
    private val sending = AtomicInt(0)

    /** The most datagrams one send call carries: what the first link says its sends can. */
    private val sendAtOnce: Int =
        when (val send = first.link.capability.send) {
            is SendBatching.OneByOne -> 1
            is SendBatching.Multi -> maxOf(1, send.maxDatagrams)
            is SendBatching.Segmented -> maxOf(1, send.maxDatagrams)
        }

    /** The most datagrams one receive call brings: what the first link says its receives can. */
    private val receiveAtOnce: Int =
        when (val receive = first.link.capability.receive) {
            is ReceiveBatching.OneByOne -> 1
            is ReceiveBatching.Multi -> receive.max
            is ReceiveBatching.Coalesced -> receive.max
        }
    private val heard = PeerKeys(senders)

    /** Where the carrying socket is bound now. */
    fun carryingLocal(): PeerKey =
        links
            .load()
            .carrying.bound.local

    /** What the poller watches for the carrying socket now. */
    fun carryingWaits(): LinkWaits =
        links
            .load()
            .carrying.bound.link.waits

    /**
     * What the poller watches for [ticket]'s socket, which is open here. Asked with another ticket it is a breach: any other answer would
     * have the poller watch one socket under two names, and the end of either would leave the carrying one unheard.
     */
    fun waitsOf(ticket: SocketTicket): LinkWaits {
        val now = links.load()
        for (i in now.beside.indices) {
            val one = now.beside[i]
            if (one.ticket == ticket && one is Alongside.Read) return one.held.bound.link.waits
        }
        if (ticket != now.carrying.ticket) throw LinkNotHeld(ticket.value)
        return now.carrying.bound.link.waits
    }

    override fun send(batch: SendBatch): BatchSent {
        while (!sending.compareAndSet(0, 1)) Unit
        try {
            return sendHeld(batch)
        } finally {
            sending.store(0)
        }
    }

    private fun sendHeld(batch: SendBatch): BatchSent {
        val now = links.load()
        var n = 0
        while (n < batch.pending) {
            val ticket = batch.socketOf(n)
            if (ticket != now.carrying.ticket) {
                // A link that does not carry is best effort, one datagram at a time: what it refuses is dropped.
                sendBeside(now.beside, ticket, batch, n)
                n++
                continue
            }
            if (now.carrying.bound.isHeld()) {
                // Dropped, as a dead path would: the connection waits, moves or ends as on one.
                n++
                continue
            }
            val link = now.carrying.bound.link
            val records = batch.run(n, sendAtOnce, segmentsPerGroup(link.capability.send), unconnectedTo)
            val run = records.count
            val took =
                when (val result = link.send(records)) {
                    is SendResult.Refused ->
                        // A send that read the links before a promotion may meet the old one closed.
                        return if (links.load() !== now) BatchSent.Replaced(n) else BatchSent.UpTo(n, result.refusal)
                    is SendResult.Took -> result.count
                }
            val consumed = minOf(took, batch.waitsFrom)
            // Refused for an earlier one, with those behind it sent: it alone is left of what the link took, and is told.
            if (batch.refusedAt < consumed && batch.refusal.answersAnEarlierOne()) {
                batch.keepRefused(consumed)
                return BatchSent.UpTo(n + consumed - 1, batch.refusal)
            }
            if (consumed < run) {
                val at = n + consumed
                return when (batch.waitsFor) {
                    // A full interface queue: QUIC's own policy for ENOBUFS (a datagram of its own that is dropped and retransmitted) applies.
                    RecordOutcome.NoBuffers -> BatchSent.UpTo(at, DatagramRefusal.NotNow.NoBuffers)
                    // A link that took fewer than it was given without saying why has no room now.
                    else -> BatchSent.UpTo(at, DatagramRefusal.NotNow.WouldBlock)
                }
            }
            // A peer's refusal of a record that was not the last is a lost datagram; QUIC retransmits it. The last one is told, as a single send's is.
            if (batch.refusedAt == run - 1) return BatchSent.UpTo(n + run - 1, batch.refusal)
            n += run
        }
        return BatchSent.All
    }

    /**
     * [batch]'s [n]th datagram, for the link beside the carrying one that [ticket] names, while it is probed: what it refuses is dropped,
     * offered once more first where the refusal is for an earlier one.
     */
    private fun sendBeside(
        beside: Array<Alongside>,
        ticket: SocketTicket,
        batch: SendBatch,
        n: Int,
    ) {
        for (i in beside.indices) {
            val one = beside[i]
            // A left link is read, never written; a ticket nothing holds goes nowhere.
            if (one.ticket == ticket &&
                one is Alongside.Open &&
                !one.held.bound.isHeld()
            ) {
                val link = one.held.bound.link
                // A probe beside the held link: a refusal is read from the batch, not from the send's answer.
                val _ = link.send(batch.run(n, most = 1, perGroup = 1, peer = unconnectedTo))
                if (batch.refusedAt == 0 && batch.refusal.answersAnEarlierOne()) {
                    val _ = link.send(batch.run(n, most = 1, perGroup = 1, peer = unconnectedTo))
                }
            }
        }
    }

    override fun receive(
        ticket: SocketTicket,
        into: ReceiveBatch,
    ): ReceiveResult {
        val now = links.load()
        if (ticket == now.carrying.ticket) return receiveFrom(now.carrying.bound.link, into)
        for (i in now.beside.indices) {
            val one = now.beside[i]
            if (one.ticket == ticket && one is Alongside.Read) return receiveBeside(one.held.bound.link, into)
        }
        return ReceiveResult.Empty
    }

    private fun receiveBeside(
        link: DatagramLink,
        into: ReceiveBatch,
    ): ReceiveResult {
        val read = receiveFrom(link, into)
        return when {
            into.room() == ReadRoom.Untouched && probing(link) == SocketProbe.Closed -> BESIDE_CLOSED
            read is ReceiveResult.Refused -> ReceiveResult.Empty
            else -> read
        }
    }

    private fun receiveFrom(
        link: DatagramLink,
        into: ReceiveBatch,
    ): ReceiveResult {
        val read = link.receive(into.begin(receiveAtOnce, heard))
        if (unconnectedTo.family != PeerFamily.Unknown) into.keepOnly(unconnectedTo)
        return read
    }

    /** A link that calls back wakes its loop: the poller has no descriptor of it to watch. */
    private fun hearsThrough(link: DatagramLink) = hearsThrough(link.waits)

    private fun hearsThrough(waits: LinkWaits) {
        when (waits) {
            is LinkWaits.Callbacks -> waits.wake.install(wake)
            is LinkWaits.Readiness, is LinkWaits.Channel, is LinkWaits.Completions -> Unit
        }
    }

    override fun placed() = onPlaced()

    override fun probe(): SocketProbe =
        probing(
            links
                .load()
                .carrying.bound.link,
        )

    override fun open(
        ticket: SocketTicket,
        bind: PeerKey,
        pin: SocketPin,
    ): Beside {
        val made = besides(bind, pin)
        // It may settle before the loop hears of it: heard first, then looked at.
        if (made is BesideLink.Arriving) hearsThrough(made.waits)
        return seated(if (made is BesideLink.Arriving) made.settle() else made, ticket)
    }

    override fun settle(ticket: SocketTicket): Beside {
        for (one in links.load().beside) {
            if (one.ticket == ticket && one is Alongside.Arriving) {
                val made = one.making.settle()
                return if (made === one.making) Beside.Arriving else seated(made, ticket)
            }
        }
        return Beside.Unsupported
    }

    /** [ticket]'s link as [made] says it stands now. */
    private fun seated(
        made: BesideLink,
        ticket: SocketTicket,
    ): Beside =
        when (made) {
            is BesideLink.Made -> {
                hearsThrough(made.bound.link)
                links.store(links.load().with(Alongside.Open(Held(made.bound, ticket, ledger))))
                Beside.Opened(made.source)
            }
            is BesideLink.Arriving -> {
                links.store(links.load().with(Alongside.Arriving(made, ticket)))
                Beside.Arriving
            }
            is BesideLink.Refused -> notHeld(ticket, Beside.Refused(made.thrown))
            is BesideLink.Unpinnable -> notHeld(ticket, Beside.Unpinnable)
            is BesideLink.Unsupported -> notHeld(ticket, Beside.Unsupported)
        }

    private fun notHeld(
        ticket: SocketTicket,
        answer: Beside,
    ): Beside {
        links.store(links.load().without(ticket))
        return answer
    }

    /** A send that read the links before this store may still complete on the old one, as it would have a moment earlier; none that reads them after does. */
    override fun carry(
        ticket: SocketTicket,
        left: LeftWrites,
    ) {
        val was = links.load()
        for (one in was.beside) {
            if (one.ticket == ticket && one is Alongside.Open) {
                val leaves =
                    when (left) {
                        LeftWrites.BestEffort -> Alongside.Open(was.carrying)
                        LeftWrites.Never -> Alongside.Left(was.carrying)
                    }
                links.store(Links(one.held, was.without(ticket).beside).with(leaves))
                return
            }
        }
    }

    override fun close(ticket: SocketTicket) {
        val was = links.load()
        for (one in was.beside) {
            if (one.ticket != ticket) continue
            links.store(was.without(ticket))
            when (one) {
                is Alongside.Arriving -> one.making.abandon()
                is Alongside.Read -> one.held.close()
            }
        }
    }

    override fun close(): SocketClosed {
        for (one in links.load().beside) close(one.ticket)
        links.load().carrying.close()
        return SocketClosed
    }
}

/** How many datagrams the kernel cuts one record's group into at most: one where the link's sends are not segmented. */
private fun segmentsPerGroup(send: SendBatching): Int =
    when (send) {
        is SendBatching.Segmented -> maxOf(1, send.maxSegments)
        is SendBatching.Multi, is SendBatching.OneByOne -> 1
    }

private val BESIDE_CLOSED = ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Closed)
