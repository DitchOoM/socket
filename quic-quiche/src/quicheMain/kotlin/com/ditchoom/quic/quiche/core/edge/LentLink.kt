@file:OptIn(ExperimentalAtomicApi::class, ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.LoopWake
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.RoomWake
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.from
import com.ditchoom.io.loop.Queue
import com.ditchoom.quic.quiche.core.udp.HeardKeys
import com.ditchoom.quic.quiche.core.udp.LentDrop
import com.ditchoom.quic.quiche.core.udp.LentDrops
import com.ditchoom.quic.quiche.core.udp.LentThrew
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.link.BoundLink
import com.ditchoom.quic.quiche.link.HeldLinks
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.network.SendRule
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** The answers of a lent channel's link, made once for each count of datagrams a call moves. */
private val GOT = Array(LENT_SLOTS + 1) { ReceiveResult.Got(it) }
private val MORE = Array(LENT_SLOTS + 1) { ReceiveResult.Backlog(it) }
private val TOOK = Array(LENT_SLOTS + 1) { SendResult.Took(it) }
private val READ_CLOSED = ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Closed)
private val SEND_CLOSED = SendResult.Refused(DatagramRefusal.LinkRefusal.Closed)

/** A lent link's run: not started, or [Live]. */
private sealed interface LentRun {
    data object Unstarted : LentRun
}

/** A lent link's run once its endpoint joined its loop: pumping, or closed. */
private sealed interface Live : LentRun {
    class Running(
        val pump: LentPump,
    ) : Live

    data object Closed : Live
}

/**
 * The [DatagramLink] of a channel the caller lent ([LentChannel]): one socket, which no poller watches and which this link never closes.
 * Its slots are made on the setup lane, where a factory without addressable memory fails the setup, and wait in its channel's claim;
 * nothing runs until its endpoint joins the loop: then the link takes the claim and the slots from the connect or serve that made it and
 * starts its [LentPump], which neither allocates nor raises. The loop copies each arrival into its receive block, and each datagram it
 * sends into a slot of the pump's outbox; with every slot taken the rest wait in the batch, and the pump wakes the loop when one frees.
 * Only the loop sends: a connection on a lent channel lends its callers no lane. The loop's side allocates nothing per datagram. [close]
 * stops the pump, or, for a link that never started, gives the claim back.
 */
@Queue
internal class LentLink(
    private val channel: LentChannel,
    private val peers: LentPeers,
    factory: BufferFactory,
    val drops: LentDrops,
) : DatagramLink {
    override val info: LinkInfo get() = LinkInfo.Nothing
    override val capability = LinkCapability(SendBatching.Multi(LENT_SLOTS), ReceiveBatching.Multi(LENT_SLOTS))
    override val roomWake: RoomWake get() = RoomWake.Signalled
    private val wake = LoopWake()
    override val waits: LinkWaits = LinkWaits.Callbacks(wake)
    private val replies = ReplyAddresses(channel.local)
    private val run = AtomicReference<LentRun>(LentRun.Unstarted)

    init {
        channel.claim.slotsMade(lentSlotsOf(factory))
    }

    override fun maxPayload(peer: PeerKey): PayloadLimit = PayloadLimit.of(MAX_DATAGRAM)

    override fun send(records: SendRecords): SendResult {
        val pump =
            when (val now = running()) {
                is Live.Running -> now.pump
                is Live.Closed -> return SEND_CLOSED
            }
        val outbox = pump.outbox
        var taken = 0
        while (taken < records.count && outbox.hasRoom()) {
            val to = records.target(taken)
            when {
                // A connected client has one peer, whatever its batch names, as a connected socket of the loop's ignores it.
                peers is LentPeers.One -> outbox.offer(records, taken, peers.sendTo)
                to.family == PeerFamily.Unknown -> drops.dropped(LentDrop.Unaddressed)
                else -> outbox.offer(records, taken, replies.of(to))
            }
            records.settle(taken++, RecordOutcome.Sent)
        }
        if (taken > 0) pump.offered()
        if (taken < records.count) {
            records.settle(taken, RecordOutcome.WouldBlock)
            pump.full()
        }
        return TOOK[taken]
    }

    override fun receive(into: ReceiveRecords): ReceiveResult {
        val pump =
            when (val now = running()) {
                is Live.Running -> now.pump
                is Live.Closed -> return READ_CLOSED
            }
        pump.reading()
        val arrivals = pump.arrivals
        var got = 0
        while (!arrivals.isEmpty()) {
            // What is left is read in the same pass, after this batch is delivered.
            if (got == into.capacity) return MORE[got]
            val length = arrivals.headLength()
            if (length > into.slotBytes) {
                into.truncated(PeerFamily.Unknown, 0, 0L, 0L, 0)
            } else {
                into.memory.set(got * into.slotBytes, arrivals.head().owner, 0, length)
                into.fill(got, got * into.slotBytes, length)
                when (peers) {
                    // The pump admitted it as the peer's, in whatever form its address came: quiche knows the peer by this one key.
                    is LentPeers.One -> into.from(got, peers.key)
                    is LentPeers.Every -> into.cameFrom(got, arrivals.headAddress())
                }
                got++
            }
            arrivals.pop()
        }
        return when (val ended = pump.end()) {
            is LentEnd.Open -> if (got == 0) ReceiveResult.Empty else GOT[got]
            // Its last arrivals are read before its end is.
            is LentEnd.Closed -> if (got == 0) READ_CLOSED else MORE[got]
            is LentEnd.Threw ->
                if (got == 0) ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Layer(LentThrew(ended.thrown))) else MORE[got]
        }
    }

    /** Whether the channel still works, as far as this link knows. */
    fun probe(): SocketProbe =
        when (val now = run.load()) {
            is LentRun.Unstarted -> SocketProbe.Open
            is Live.Running ->
                when (now.pump.end()) {
                    is LentEnd.Open -> SocketProbe.Open
                    is LentEnd.Closed, is LentEnd.Threw -> SocketProbe.Closed
                }
            is Live.Closed -> SocketProbe.Closed
        }

    /** The endpoint joined its loop: the pump starts, before the loop first reads or sends. */
    fun placed() {
        running()
    }

    /** An address of [peer] is made again should it come back. */
    override fun forget(peer: PeerKey) = Unit

    /** Ends this link's use of the channel, which stays open; one that never started gives its claim and slots back. */
    override fun close(): LinkClosed {
        when (val was = run.exchange(Live.Closed)) {
            is LentRun.Unstarted -> channel.claim.closedUnstarted()
            is Live.Running -> was.pump.close()
            is Live.Closed -> Unit
        }
        return LinkClosed.Closed
    }

    /** Loop thread: the run, started when the endpoint joined the loop ([placed]). */
    private fun running(): Live =
        when (val now = run.load()) {
            is Live -> now
            is LentRun.Unstarted -> start(now)
        }

    /** Loop thread, once: takes the claim and the slots; a close that came meanwhile closes the pump at once. */
    private fun start(unstarted: LentRun.Unstarted): Live {
        val started =
            when (val taken = channel.claim.start()) {
                is Start.Taken -> Live.Running(LentPump(channel, peers, taken.slots, drops, wake::fire))
                is Start.EntryLetGo -> Live.Closed
            }
        if (run.compareAndSet(unstarted, started)) return started
        when (started) {
            is Live.Running -> started.pump.close()
            is Live.Closed -> Unit
        }
        return Live.Closed
    }
}

/** Producer, after [LentRing.hasRoom]: record [index] of [records] goes to [to]. */
private fun LentRing.offer(
    records: SendRecords,
    index: Int,
    to: SocketAddress,
) {
    val length = records.length(index)
    fillNext(records.memory, length, records.offset(index))
    publish(length, to)
}

/** The one link of a lent channel, for its endpoint; what the pump has news of [wake]s the loop. A caller's channel is in no tally of ours. */
internal fun StackSocket.Lent.links(wake: () -> Unit): HeldLinks {
    val link = LentLink(channel, peers, factory, drops)
    return HeldLinks(
        BoundLink(link, local, SendRule.Always),
        LinkLedger(),
        { link.probe() },
        senders =
            when (peers) {
                is LentPeers.One -> HeardKeys.ONE
                is LentPeers.Every -> HeardKeys.MANY
            },
        wake = wake,
        onPlaced = link::placed,
    )
}
