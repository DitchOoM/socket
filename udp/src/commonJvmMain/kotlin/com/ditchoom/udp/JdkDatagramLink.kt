@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.ChannelWait
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.EarlyRefusal
import com.ditchoom.io.datagram.EntrySet
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkFacts
import com.ditchoom.io.datagram.LinkFamilies
import com.ditchoom.io.datagram.LinkGroupReach
import com.ditchoom.io.datagram.LinkHonours
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PathEpoch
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
import com.ditchoom.io.datagram.SendWait
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.loop.interruptPutAside
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.transport.datagram.close
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.UnsupportedAddressTypeException

/**
 * One non-blocking JDK [DatagramChannel] as a [DatagramLink]: one datagram per system call in each direction, sent from and
 * received into the one block of memory the caller lends, with no copy but the last slot of a full pass (see [receive]).
 *
 * Its [waits] is the channel itself ([LinkWaits.Channel]), watched by the loop's selector, and a send the socket would not
 * take is a [RecordOutcome.WouldBlock] that sets [sendWait] to [SendWait.SocketFull], so the loop waits for the socket to take
 * writes rather than ask again on a timer ([roomWake] is [RoomWake.Signalled]). The system's "no buffer space" (a full interface
 * queue, not a full socket) is a [RecordOutcome.NoBuffers] and [SendWait.QueueFull]: the socket takes writes at once, so the host
 * asks again on its own timer.
 *
 * A datagram of the peer the last one came from makes nothing. One of another peer makes the JDK's own sender address and the copy of its
 * bytes the JDK gives out; the address is handed on as bits, so what a datagram costs does not depend on how many peers a link hears.
 */
internal class JdkDatagramLink(
    initial: DatagramChannel,
    /** Closes the channel it is given and opens its replacement on the same address; it may throw [IOException]. */
    private val reopening: (DatagramChannel) -> DatagramChannel,
    private val connected: Boolean,
    private val factory: BufferFactory,
    private val maxCachedPeers: Int,
    private val spec: LinkSpec,
    limits: InterfaceLimits,
    /** Where [initial] is bound; a re-opened channel is bound to the same address. */
    private val local: PeerKey,
) : DatagramLink,
    SeatedLink {
    // The JDK opens IPv6 with IPv4 or not at all, so what comes from IPv4 to a group link of IPv6 is dropped here.
    private val ipv4Senders: Ipv4Senders =
        if (spec.bind is LinkBind.Group && spec.bind.stack == GroupStack.V6) Ipv4Senders.Dropped else Ipv4Senders.Heard

    // Windows reports a connected socket's ICMP port-unreachable only on a read; Linux, macOS and Android raise it on the next send.
    override val info: LinkInfo =
        LinkInfo
            .Nothing
            .with(LinkFacts.Peer, peerOf(initial))
            .with(
                LinkFacts.EarlyRefusal,
                when {
                    // No system says it to a socket of any peer.
                    !connected -> EarlyRefusal.NotGiven
                    HostErrnos.current == HostErrnos.Windows -> EarlyRefusal.OnARead
                    else -> EarlyRefusal.OnALaterSend
                },
            ).with(LinkFacts.Fragmentation, fragmentationOf(initial))
            .with(LinkFacts.Families, if (ipv4Senders == Ipv4Senders.Dropped) LinkFamilies.V6 else familiesOf(local))
            .with(
                LinkFacts.Honours,
                if (spec.bind is LinkBind.Group) EntrySet.of(LinkHonours.GroupVia, LinkHonours.GroupHopLimit) else EntrySet.none(),
            ).with(LinkFacts.Groups, if (spec.bind is LinkBind.Group) untold(platformGroupReach) else LinkGroupReach.NotAGroupLink)

    /** The groups this channel joined, and what its datagrams to them go out with: nothing on a link that joins none. */
    private val multicast: JdkMulticast =
        when (spec.bind) {
            is LinkBind.Group -> JdkMulticast.Joins(initial, spec, limits)
            is LinkBind.At, is LinkBind.Wildcard -> JdkMulticast.None
        }

    val groups: LinkGroups
        get() =
            when (multicast) {
                is JdkMulticast.Joins -> multicast.groups
                JdkMulticast.None -> LinkGroups.None
            }

    @Volatile private var channel: DatagramChannel = initial

    @Volatile private var closed = false

    @Volatile private var seat: LinkSeat = LinkSeat.Nobody

    override val capability = LinkCapability(SendBatching.OneByOne, ReceiveBatching.OneByOne)
    override val waits: LinkWaits = LinkWaits.Channel(ChannelWait { channel })
    override val roomWake: RoomWake = RoomWake.Signalled

    override var sendWait: SendWait = SendWait.Open
        private set

    override var pathEpoch: PathEpoch = PathEpoch.First
        private set

    private val sendViews = JdkViews()
    private val receiveViews = JdkViews()

    // A slot's worth and a byte, for the last slot of a pass, which has no byte after it to tell a cut datagram by.
    // Taken from the factory, so given back to it: when a larger one replaces it, and by whichever party is last out of a closed link.
    private var tail: Tail = Tail.None
    private val results = PassResults()
    private val sender = LastSender()
    private val handoff = LastOutHandoff()
    private val targets = HashMap<PeerKey, InetSocketAddress>()

    private val limit = LinkLimit(limits)

    override fun maxPayload(peer: PeerKey): PayloadLimit = limit.of(localOf(channel))

    override fun send(records: SendRecords): SendResult {
        if (closed) return SendResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        val view =
            when (val lent = sendViews.of(records.memory)) {
                is JdkView.Of -> lent.bytes
                JdkView.None -> return SendResult.Refused(DatagramRefusal.LinkRefusal.Broken.Invalid)
            }
        val channel = channel
        results.sending(records.count)
        val buffer: Buffer = view
        for (n in 0 until records.count) {
            val offset = records.offset(n)
            buffer.limit(offset + records.length(n)).position(offset)
            // A datagram no UDP socket carries, named here and not by the OS's words for it: Windows' differ by call and by language.
            if (records.length(n) > MAX_UDP_PAYLOAD) {
                records.settle(n, tooLarge)
                continue
            }
            val to = if (connected) null else targetOf(records.target(n))
            if (!connected && to == null) {
                // A key that names no address cannot be sent to: that record is refused, the others go on.
                records.settle(n, unaddressable)
                continue
            }
            val toGroup = !connected && multicast is JdkMulticast.Joins && records.target(n).isGroup()
            if (toGroup && namesTwoInterfaces(records.target(n), records.options(n))) {
                records.settle(n, noInterface)
                continue
            }
            val outcome: RecordOutcome =
                try {
                    // Socket options are set for a group, which a close or the system can refuse as it can the send.
                    if (toGroup && !(multicast as JdkMulticast.Joins).prepare(records.options(n))) {
                        noInterface
                    } else {
                        val written = interruptPutAside { if (to == null) channel.write(view) else channel.send(view, to) }
                        if (written == 0) return blocked(records, n, SendWait.SocketFull, RecordOutcome.WouldBlock)
                        RecordOutcome.Sent
                    }
                } catch (e: UnsupportedAddressTypeException) {
                    // An address of a family this socket cannot reach (an IPv6 target of an IPv4 socket): that peer is refused, the others go on.
                    unaddressable
                } catch (e: IOException) {
                    when (val refusal = sendRefusalOf(e, records.length(n), toGroup)) {
                        DatagramRefusal.NotNow.WouldBlock -> return blocked(records, n, SendWait.SocketFull, RecordOutcome.WouldBlock)
                        DatagramRefusal.NotNow.NoBuffers ->
                            // One interface's queue: a datagram to a group is gone, and what leaves by the others goes on.
                            if (toGroup) {
                                RecordOutcome.NoBuffers
                            } else {
                                return blocked(records, n, SendWait.QueueFull, RecordOutcome.NoBuffers)
                            }
                        DatagramRefusal.PeerRefusal.Unreachable.Host ->
                            // Android's IPv4 channel hands an IPv6 target to the system, which has no route: the address is what is wrong.
                            if (to != null && isOfNoFamilyOf(local, records.target(n))) unaddressable else noRouteToHost
                        DatagramRefusal.PeerRefusal.Unreachable.Interface -> noInterface
                        is DatagramRefusal.PeerRefusal -> RecordOutcome.Refused(refusal)
                        else -> return refusedAt(n, refusal)
                    }
                }
            sendWait = SendWait.Open
            records.settle(n, outcome)
        }
        return results.took(records.count)
    }

    /** Record [n] stays, and so do the ones after it: the link waits [why], and the call took the [n] before it. */
    private fun blocked(
        records: SendRecords,
        n: Int,
        why: SendWait,
        outcome: RecordOutcome,
    ): SendResult {
        sendWait = why
        records.settle(n, outcome)
        return results.took(n)
    }

    /** A refusal of the whole socket at record [n]: the records before it were settled and consumed, and the call says why it stopped. */
    private fun refusedAt(
        n: Int,
        refusal: DatagramRefusal,
    ): SendResult = if (n == 0) SendResult.Refused(refusal.forPass()) else results.took(n)

    private val unaddressable = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.SendFailed(DatagramRefusal.LinkRefusal.Broken.Invalid))

    private val noRouteToHost = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Host)

    private val noInterface = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Interface)

    private val tooLarge = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.TooLarge.Over(MAX_UDP_PAYLOAD.bytes))

    override fun receive(into: ReceiveRecords): ReceiveResult {
        if (closed) return ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        // A party inside the receive may be using the tail, so a close from another thread frees it only once this one is out.
        if (handoff.enter() === LastOutHandoff.Admission.Refused) return ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        try {
            return receiveAdmitted(into)
        } finally {
            leave(handoff)
        }
    }

    private fun receiveAdmitted(into: ReceiveRecords): ReceiveResult {
        val view =
            when (val lent = receiveViews.of(into.memory)) {
                is JdkView.Of -> lent.bytes
                JdkView.None -> return ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Broken.Invalid)
            }
        val channel = channel
        val slot = into.slotBytes
        val memoryCapacity = into.memory.capacity
        results.receiving(into.capacity)
        var got = 0
        var cut = 0
        var strangers = 0
        val buffer: Buffer = view
        while (got + cut + strangers < into.capacity) {
            val offset = got * slot
            // A slot is one byte longer than a datagram may be, so one that fills it was cut. The byte lands in the next
            // slot, which is written after this one is read; the last slot of the block has no next one, so it takes a tail.
            val roomy = offset + slot < memoryCapacity
            val target: ByteBuffer
            if (roomy) {
                buffer.limit(offset + slot + 1).position(offset)
                target = view
            } else {
                target = tailOf(slot)
                (target as Buffer).clear()
            }
            val from: java.net.SocketAddress? =
                try {
                    interruptPutAside { channel.receive(target) }
                } catch (e: IOException) {
                    // Datagrams already read in this call are delivered first. A notice about the path is raised again to nobody (it is
                    // consumed), so the next call reads on; what is wrong with the socket itself, the next call meets again.
                    if (got + cut > 0) break
                    return readRefusalOf(e).asReceiveResult(peerOf(channel))
                }
            if (from !is InetSocketAddress) break
            if (ipv4Senders == Ipv4Senders.Dropped && from.address is Inet4Address) {
                strangers++
                continue
            }
            val length = if (roomy) (target as Buffer).position() - offset else (target as Buffer).position()
            if (length > slot) {
                sender.become(from)
                into.truncated(sender.family, sender.port, sender.hi, sender.lo, sender.scope)
                cut++
                continue
            }
            if (!roomy) {
                // The tail's datagram goes into the block's last slot: the one copy a full pass costs.
                (target as Buffer).flip()
                buffer.limit(offset + length).position(offset)
                view.put(target)
            }
            into.fill(got, offset, length)
            sender.become(from)
            into.from(got, sender.family, sender.port, sender.hi, sender.lo, sender.scope)
            got++
        }
        if (got + cut + strangers == 0) return ReceiveResult.Empty
        val atCapacity = got + cut + strangers == into.capacity
        return if (atCapacity) results.backlog(got) else results.got(got)
    }

    /** The one peer [channel] is connected to, or none: a closed channel has none either. */
    private fun peerOf(channel: DatagramChannel): PeerKey {
        if (!connected) return PeerKey.Unknown
        return try {
            val remote = channel.remoteAddress
            if (remote is InetSocketAddress) remote.toPeerKey() else PeerKey.Unknown
        } catch (closed: IOException) {
            PeerKey.Unknown
        }
    }

    override fun forget(peer: PeerKey) {
        targets.remove(peer)
    }

    override fun seated(seat: LinkSeat): Seating {
        if (handoff.enter() === LastOutHandoff.Admission.Refused) return Seating.LinkClosed
        this.seat = seat
        if (!closed) return Seating.Taken
        // A close on another thread may have looked for the seat before it was there.
        unseated()
        return Seating.LinkClosed
    }

    override fun unseated() {
        seat = LinkSeat.Nobody
        leave(handoff)
    }

    /**
     * Any thread. Where a loop watches the socket, the loop closes the channel when it lets go of it, as [QnetDatagramLink] does: the JDK
     * takes the channel's state lock across the work of a close (a group's membership drop among it), and a loop that reads, sends or
     * registers on the channel waits for that lock; a closing thread that is descheduled inside it would hold up every link of the loop.
     * With nobody inside, the caller closes it here, as no loop has it.
     */
    override fun close(): LinkClosed {
        closed = true
        return when (handoff.closeAndExit()) {
            LastOutHandoff.Shut.AlreadyClosed -> LinkClosed.Closed
            LastOutHandoff.Shut.LastOut -> release()
            LastOutHandoff.Shut.OthersInside -> {
                seat.linkClosed()
                LinkClosed.Closed
            }
        }
    }

    /** Closes the channel and gives the tail back, once: by whichever party is last out of a closed link. */
    private fun release(): LinkClosed {
        val result =
            try {
                channel.close()
                LinkClosed.Closed
            } catch (e: IOException) {
                LinkClosed.Failed(refusalOf(e, 0).forClose())
            }
        giveBack(tail)
        tail = Tail.None
        return result
    }

    /** Marks the link closed for receivers; the party that is last out, which may be this one, closes the channel and gives the tail back. */
    private fun closeHandoff() {
        if (handoff.close() === LastOutHandoff.Closing.Admitted) {
            seat.linkClosed()
            leave(handoff)
        }
    }

    private fun leave(held: LastOutHandoff) {
        if (held.exit() === LastOutHandoff.Departure.LastOut) release()
    }

    /**
     * Replaces the channel with a new one on the same address, as a socket re-opened on another network: a new [PathEpoch].
     * The old socket goes first, because the new one binds the same port; when no new one can be opened the link is closed. It is a party in
     * the link like a receive: a [close] from another thread that comes meanwhile closes the new channel too.
     */
    fun reopen(): Reopened {
        if (handoff.enter() === LastOutHandoff.Admission.Refused) return Reopened.LinkClosed
        try {
            return reopenAdmitted()
        } finally {
            leave(handoff)
        }
    }

    private fun reopenAdmitted(): Reopened {
        seat.socketLeaves()
        val fresh =
            try {
                reopening(channel)
            } catch (e: IOException) {
                closed = true
                closeHandoff()
                return Reopened.Refused(refusalOf(e, 0).forOpen())
            }
        channel = fresh
        if (closed) {
            // The close closed the channel it found, which may have been the old one.
            fresh.close()
            return Reopened.LinkClosed
        }
        multicast.moveTo(fresh)
        limit.reopened()
        pathEpoch = pathEpoch.next()
        sendWait = SendWait.Open
        seat.socketCame()
        return Reopened.SameEndpoint
    }

    val isClosed: Boolean get() = closed

    private fun targetOf(peer: PeerKey): InetSocketAddress? {
        if (peer.port == 0) return null
        val known = targets[peer]
        if (known != null) return known
        val made = peer.toInetSocketAddress() ?: return null
        if (targets.size >= maxCachedPeers) targets.clear()
        targets[peer] = made
        return made
    }

    /**
     * What [e] refused a datagram of [attempted] bytes for. Only "message too long" asks for a limit: any other refusal reads nothing. One
     * interface that has no address or route for a group is that datagram's trouble, and so is, on a link of any peer, what else the system
     * holds against its target ([forRecordOfAnyPeer]).
     */
    private fun sendRefusalOf(
        e: IOException,
        attempted: Int,
        toGroup: Boolean,
    ): DatagramRefusal =
        when (val refusal = refusalOf(e, 0)) {
            is DatagramRefusal.PeerRefusal.TooLarge -> {
                val named = refusedLimitBytes(spec.fragmentation, attempted, limit.refused(localOf(channel), attempted))
                if (named > 0) DatagramRefusal.PeerRefusal.TooLarge.Over(named.bytes) else refusal
            }
            DatagramRefusal.PeerRefusal.Unreachable.Host, DatagramRefusal.LinkRefusal.NetworkGone, is DatagramRefusal.Address ->
                if (toGroup) DatagramRefusal.PeerRefusal.Unreachable.Interface else refusal.forThisRecord()
            else -> refusal.forThisRecord()
        }

    private fun DatagramRefusal.forThisRecord(): DatagramRefusal = if (connected) forRecordOfOnePeer() else forRecordOfAnyPeer()

    private fun tailOf(slot: Int): ByteBuffer {
        val held = tail
        if (held is Tail.Held && held.view.capacity() >= slot + 1) return held.view
        val memory = factory.allocate((slot + 1).bytes)
        val made =
            when (val view = jdkViewOf(memory)) {
                is JdkView.Of -> view.bytes
                JdkView.None -> {
                    memory.freeNativeMemory()
                    error("the factory's memory is not a JDK buffer")
                }
            }
        // The smaller one is given back only once the larger one exists, so a refused allocation leaves the link its tail.
        giveBack(held)
        tail = Tail.Held(memory, made)
        return made
    }

    private fun giveBack(held: Tail) {
        when (held) {
            is Tail.Held -> held.memory.freeNativeMemory()
            Tail.None -> Unit
        }
    }

    /** The receive tail: nothing until a pass needs one, then the factory's memory and the JDK's view of it. */
    private sealed interface Tail {
        data object None : Tail

        class Held(
            val memory: PlatformBuffer,
            val view: ByteBuffer,
        ) : Tail
    }

    /** What becomes of a datagram from an IPv4 sender. */
    private enum class Ipv4Senders { Heard, Dropped }

    private companion object {
        /** What a channel bound to [local] hears: IPv6's wildcard is always both, as the JDK opens it. */
        fun familiesOf(local: PeerKey): LinkFamilies =
            when (local.family) {
                PeerFamily.V4 -> LinkFamilies.V4
                PeerFamily.V6 -> if (local.hi == 0L && local.lo == 0L) LinkFamilies.Both else LinkFamilies.V6
                PeerFamily.Unknown -> LinkFamilies.Unsaid
            }

        /** An IPv6 [target] of a link bound to an IPv4 address: no route could make it reachable. */
        fun isOfNoFamilyOf(
            local: PeerKey,
            target: PeerKey,
        ): Boolean = local.family == PeerFamily.V4 && target.family == PeerFamily.V6

        /** The JDK's receive says no more of a datagram than who sent it. */
        fun untold(reach: LinkGroupReach): LinkGroupReach = if (reach == LinkGroupReach.Ready) LinkGroupReach.ReadyUntold else reach

        fun localOf(channel: DatagramChannel): PeerKey =
            try {
                (channel.localAddress as? InetSocketAddress)?.toPeerKey() ?: PeerKey.Unknown
            } catch (closed: IOException) {
                PeerKey.Unknown
            }

        const val MAX_UDP_PAYLOAD = 65_507
    }
}
