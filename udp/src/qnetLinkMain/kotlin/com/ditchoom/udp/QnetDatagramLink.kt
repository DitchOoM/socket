@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.EarlyRefusal
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.EntrySet
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkFacts
import com.ditchoom.io.datagram.LinkFamilies
import com.ditchoom.io.datagram.LinkGroupReach
import com.ditchoom.io.datagram.LinkHonours
import com.ditchoom.io.datagram.LinkTells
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
import com.ditchoom.io.datagram.SendFragmentation
import com.ditchoom.io.datagram.SendMark
import com.ditchoom.io.datagram.SendOptions
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.SendWait
import com.ditchoom.io.datagram.Via
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import kotlin.concurrent.Volatile

/**
 * One datagram socket as a [DatagramLink] over qnet, on the JVM, Android, Linux and Apple: up to a batch of datagrams per system call in each direction
 * (`sendmmsg`, `UDP_SEGMENT`, `recvmmsg`, `UDP_GRO` on Linux and Android; `sendmsg_x` and `recvmsg_x` on macOS) as far as the kernel and [UdpBatching] allow, sent from and received into
 * the one block of memory the caller lends, with no copy.
 *
 * Its [waits] is the descriptor ([LinkWaits.Readiness]) for the loop's poller, and a send the socket would not take is a
 * [RecordOutcome.WouldBlock] that sets [sendWait] to [SendWait.SocketFull], so the loop waits for the socket to take writes
 * ([RoomWake.Signalled]). "No buffer space" from the interface queue is a [RecordOutcome.NoBuffers] and [SendWait.QueueFull]: the
 * socket takes writes at once, so the host asks again on its own timer.
 *
 * Per datagram this makes nothing: records are written into native memory made once, addresses are handed on as bits, and the
 * results are objects made once per count. A refusal of a peer makes the objects that say why.
 *
 * Any thread may [close]; the descriptor is released by whichever party is last out ([LastOutHandoff]), so a call never meets
 * a descriptor number the process has reused. Everything else is one thread at a time, the loop's.
 */
internal class QnetDatagramLink(
    private val calls: QnetSocketCalls,
    first: MadeSocket.Ready,
    private val spec: LinkSpec,
    private val factory: BufferFactory,
    limits: InterfaceLimits,
) : DatagramLink,
    SeatedLink {
    override val info: LinkInfo = infoOf(first, spec)

    private var socket: MadeSocket.Ready = first

    // False between a re-open closing the old descriptor and the new one being made, and after the last party released it: so a
    // descriptor is closed once, and never by the number the process may have given to another socket. Read and written only by a
    // party inside the link, or the one that is last out, which the handoff orders.
    private var descriptorOpen = true

    @Volatile private var handoff = LastOutHandoff()

    @Volatile private var seat: LinkSeat = LinkSeat.Nobody

    private val connected = spec.peering is Peering.OnePeer

    // The kernel reaches an IPv4 peer over this IPv6 socket as IPv4-mapped: an ECN mark then rides IP_TOS, not IPV6_TCLASS.
    private val connectedMapped =
        when (val peering = spec.peering) {
            Peering.AnyPeer -> false
            is Peering.OnePeer -> peering.peer.family == PeerFamily.V4 && first.family == 6
        }

    private var sendMode = Qn.IO_ONE
    private var receiveMode = Qn.IO_ONE
    private var receiveCoalesced = false

    /** What the next read answers before it asks the kernel: an error that a call answered beside datagrams. [ReceiveResult.Empty] for none. */
    private var putAside: ReceiveResult = ReceiveResult.Empty

    override var capability: LinkCapability = LinkCapability(SendBatching.OneByOne, ReceiveBatching.OneByOne)
        private set

    override var waits: LinkWaits = LinkWaits.Readiness(first.fd)
        private set

    override val roomWake: RoomWake = RoomWake.Signalled

    override var sendWait: SendWait = SendWait.Open
        private set

    override var pathEpoch: PathEpoch = PathEpoch.First
        private set

    private val limit = LinkLimit(limits)

    private val results = PassResults()
    private var sendRecords = Scratch.of(factory, MIN_RECORDS * Qn.SEND_RECORD)
    private var receiveRecords = Scratch.of(factory, MIN_RECORDS * Qn.RECV_RECORD)

    init {
        chooseBatching()
    }

    /** The newest batching the kernel offered when this socket opened and the spec allows, the first time and again after a re-open. */
    private fun chooseBatching() {
        val s = socket
        val multi = s.batches(spec)
        val segments = s.cutsSegments(spec)
        sendMode =
            if (segments) {
                Qn.IO_SEGMENT
            } else if (multi) {
                Qn.IO_MULTI
            } else {
                Qn.IO_ONE
            }
        receiveCoalesced = multi && s.gro == GroState.On
        receiveMode = if (multi) Qn.IO_MULTI else Qn.IO_ONE
        capability = capabilityNow(s)
    }

    private fun capabilityNow(s: MadeSocket.Ready): LinkCapability {
        val send =
            when (sendMode) {
                Qn.IO_SEGMENT -> SendBatching.Segmented(MAX_BATCH, s.segmentCeiling)
                Qn.IO_MULTI -> SendBatching.Multi(MAX_BATCH)
                else -> SendBatching.OneByOne
            }
        val receive =
            when {
                receiveCoalesced -> ReceiveBatching.Coalesced(Qn.GRO_MAX_DATAGRAMS)
                receiveMode == Qn.IO_MULTI -> ReceiveBatching.Multi(MAX_BATCH)
                else -> ReceiveBatching.OneByOne
            }
        return LinkCapability(send, receive)
    }

    override fun maxPayload(peer: PeerKey): PayloadLimit = limit.of(socket.local)

    // ------------------------------------------------------------------------------------------------------------- send

    override fun send(records: SendRecords): SendResult {
        if (handoff.enter() === LastOutHandoff.Admission.Refused) return SendResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        try {
            return sendAdmitted(records)
        } finally {
            leave()
        }
    }

    private fun sendAdmitted(records: SendRecords): SendResult {
        val count = records.count
        results.sending(count)
        if (count == 0) return results.took(0)
        val memory =
            (
                records.memory.nativeMemoryAccess ?: return SendResult.Refused(
                    DatagramRefusal.LinkRefusal.Broken.Invalid,
                )
            ).nativeAddress.toLong()
        var asked = false
        for (i in 0 until count) if (records.options(i) != SendOptions.Plain) asked = true
        var at = 0
        while (at < count) {
            if (!addressable(records, at)) {
                // A key that names no address cannot be sent to: that record is refused, the others go on.
                records.settle(at, unaddressable)
                at++
                continue
            }
            if (asked && namesTwoInterfaces(targetOf(records, at), records.options(at))) {
                records.settle(at, noInterface)
                at++
                continue
            }
            val first = records.offset(at)
            // A run of records at one stride is one call; the ring's wrap, and a record that is refused here, end it.
            var run = 1
            var stride = 0
            if (at + 1 < count && sendable(records, at + 1, asked)) {
                stride = records.offset(at + 1) - first
                if (stride > 0) {
                    run = 2
                    while (at + run < count &&
                        sendable(records, at + run, asked) &&
                        records.offset(at + run) - records.offset(at + run - 1) == stride
                    ) {
                        run++
                    }
                } else {
                    stride = 0
                }
            }
            if (run * Qn.SEND_RECORD > sendRecords.bytes) sendRecords = sendRecords.grown(factory, run * Qn.SEND_RECORD)
            val room = sendRecords.address
            for (k in 0 until run) writeSendRecord(sendRecords, k * Qn.SEND_RECORD, records, at + k, asked)
            val result =
                calls.send(
                    socket.fd,
                    socket.family,
                    sendModeWord(asked),
                    memory + first,
                    stride,
                    room,
                    run,
                    socket.segmentCeiling,
                )
            val taken = (result and 0xffffffffL).toInt()
            val code = ((result shr 32) and 0xffffL).toInt()
            if (result and Qn.RESULT_SEGMENT_REFUSED != 0L) stepSendDown(Qn.IO_MULTI)
            if (taken > 0) sendWait = SendWait.Open
            for (k in 0 until taken) records.settle(at + k, RecordOutcome.Sent)
            at += taken
            if (code == 0) continue
            // The record at [at] is the one the kernel refused.
            if (code == Qn.ENOSYS && sendMode != Qn.IO_ONE) {
                // The kernel (or a filter) has no batched send: one datagram per call from now on, and this record again.
                stepSendDown(Qn.IO_ONE)
                continue
            }
            when (val refusal = refusalOfSend(code, records, at)) {
                DatagramRefusal.NotNow.WouldBlock -> {
                    sendWait = SendWait.SocketFull
                    records.settle(at, RecordOutcome.WouldBlock)
                    return results.took(at)
                }
                // The interface queue is full though the socket takes writes: a wait for writability would end at once, so the host's timer is the wait.
                DatagramRefusal.NotNow.NoBuffers -> {
                    if (!connected && records.target(at).isGroup()) {
                        // One interface's queue: the datagram is gone, and what leaves by the others goes on.
                        records.settle(at, RecordOutcome.NoBuffers)
                        at++
                        sendWait = SendWait.Open
                        continue
                    }
                    sendWait = SendWait.QueueFull
                    records.settle(at, RecordOutcome.NoBuffers)
                    return results.took(at)
                }
                is DatagramRefusal.PeerRefusal -> {
                    records.settle(at, RecordOutcome.Refused(refusal))
                    at++
                    sendWait = SendWait.Open
                }
                else -> return if (at == 0) SendResult.Refused(refusal.forPass()) else results.took(at)
            }
        }
        return results.took(count)
    }

    // An unconnected record is addressable when its key names an address this socket can reach: an IPv6 key is out of reach of a socket
    // of IPv4 (the kernel would answer EAFNOSUPPORT, a refusal of that peer and not of the socket). Nor is port 0 one, which one system
    // refuses as an argument, another as an address, and a third takes.
    private fun addressable(
        records: SendRecords,
        index: Int,
    ): Boolean {
        if (connected) return true
        val target = records.target(index)
        if (target.port == 0) return false
        val family = target.family
        return family == PeerFamily.V4 || (family == PeerFamily.V6 && socket.family == 6)
    }

    private fun sendable(
        records: SendRecords,
        index: Int,
        asked: Boolean,
    ): Boolean = addressable(records, index) && !(asked && namesTwoInterfaces(targetOf(records, index), records.options(index)))

    /** Where record [index] goes: a connected link's go to its peer, whatever they name. */
    private fun targetOf(
        records: SendRecords,
        index: Int,
    ): PeerKey =
        when (val peering = spec.peering) {
            Peering.AnyPeer -> records.target(index)
            is Peering.OnePeer -> peering.peer
        }

    private val unaddressable = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.SendFailed(DatagramRefusal.LinkRefusal.Broken.Invalid))

    private val noInterface = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Interface)

    private fun sendModeWord(asked: Boolean): Int {
        var word = sendMode or (socket.source.code shl Qn.SOURCE_SHIFT)
        if (asked) word = word or Qn.SEND_OPTIONS or (if (connectedMapped) Qn.SEND_MAPPED else 0)
        return word
    }

    private fun writeSendRecord(
        room: Scratch,
        at: Int,
        records: SendRecords,
        index: Int,
        asked: Boolean,
    ) {
        room.putInt(at, records.length(index))
        room.putKey(at + Qn.SEND_TARGET, if (connected) PeerKey.Unknown else records.target(index))
        room.putKey(at + Qn.SEND_SOURCE, records.source(index))
        if (!asked) return
        val options = records.options(index)
        room.putInt(at + Qn.SEND_TOS, (options.dscp().codepoint shl DSCP_SHIFT) or ecnCodepoint(options.mark()))
        room.putInt(at + Qn.SEND_VIA, options.via().fold(known = { it.value.toInt() }, unknown = { 0 }))
        val hops = options.hopLimit().fold(known = { it }, unknown = { 0 })
        // Where the kernel takes no word on it per datagram, the socket's own setting is what each one gets, as LinkInfo says.
        val fragment = if (socket.fragmentation == FragmentationSaid.PerDatagram) fragmentAsk(options.fragmentation()) else 0
        room.putInt(at + Qn.SEND_ASKS, hops or (fragment shl Qn.ASK_FRAGMENT_SHIFT))
    }

    private fun fragmentAsk(mode: SendFragmentation): Int =
        when (mode) {
            SendFragmentation.LinkDefault -> 0
            SendFragmentation.Forbidden -> Qn.FRAGMENT_FORBIDDEN
            SendFragmentation.Allowed -> Qn.FRAGMENT_ALLOWED
        }

    /**
     * What the kernel's refusal of record [at] is about. A datagram that names its own way out (an interface, an address's scope, or the local
     * address a wildcard socket is to answer from) and is refused for it is refused alone: that interface or address is gone or has no route,
     * and the socket and every other peer are as they were. So is a group that no interface routes now.
     * On a link of any peer the same holds for whatever else the kernel holds against that one target ([forRecordOfAnyPeer]), and on one
     * of one peer for word of the path to it ([forRecordOfOnePeer]).
     */
    private fun refusalOfSend(
        code: Int,
        records: SendRecords,
        at: Int,
    ): DatagramRefusal {
        val interfaceTrouble =
            when (code) {
                Qn.ENODEV -> true
                Qn.ENETUNREACH, Qn.EADDRNOTAVAIL -> namesItsWayOut(records, at) || (!connected && records.target(at).isGroup())
                // Linux's word for an address that is not this host's, or not on the interface named; without either it is a broken call.
                Qn.EINVAL -> namesItsWayOut(records, at)
                Qn.EHOSTUNREACH -> records.options(at).via() != Via.Unknown || (!connected && records.target(at).isGroup())
                else -> false
            }
        if (interfaceTrouble) return DatagramRefusal.PeerRefusal.Unreachable.Interface
        val refusal = refusalOfQnetSend(code, if (code == Qn.EMSGSIZE) refusedLimit(records.length(at)) else 0)
        return if (connected) refusal.forRecordOfOnePeer() else refusal.forRecordOfAnyPeer()
    }

    private fun namesItsWayOut(
        records: SendRecords,
        at: Int,
    ): Boolean =
        records.options(at).via() != Via.Unknown ||
            targetOf(records, at).scope != 0 ||
            (socket.source == SendSource.Named && records.source(at).family != PeerFamily.Unknown)

    private fun ecnCodepoint(mark: SendMark): Int =
        when (mark) {
            SendMark.NotEct -> 0
            SendMark.Ect1 -> 1
            SendMark.Ect0 -> 2
        }

    private fun stepSendDown(to: Int) {
        sendMode = to
        capability = capabilityNow(socket)
    }

    // --------------------------------------------------------------------------------------------------------- receive

    override fun receive(into: ReceiveRecords): ReceiveResult {
        if (handoff.enter() === LastOutHandoff.Admission.Refused) return ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        try {
            return receiveAdmitted(into)
        } finally {
            leave()
        }
    }

    private fun receiveAdmitted(into: ReceiveRecords): ReceiveResult {
        val aside = putAside
        if (aside !== ReceiveResult.Empty) {
            putAside = ReceiveResult.Empty
            return aside
        }
        val memory =
            (
                into.memory.nativeMemoryAccess ?: return ReceiveResult.Refused(
                    DatagramRefusal.LinkRefusal.Broken.Invalid,
                )
            ).nativeAddress.toLong()
        val asked = minOf(into.capacity, MAX_BATCH)
        results.receiving(asked)
        val slot = into.slotBytes
        var retried = false
        while (true) {
            if (asked * Qn.RECV_RECORD > receiveRecords.bytes) receiveRecords = receiveRecords.grown(factory, asked * Qn.RECV_RECORD)
            val room = receiveRecords.address
            for (i in 0 until asked) receiveRecords.putLong(i * Qn.RECV_RECORD, memory + i.toLong() * slot)
            val result =
                if (receiveCoalesced) {
                    calls.receiveCoalesced(socket.fd, room, asked, slot)
                } else {
                    calls.receive(socket.fd, receiveMode, room, asked, slot)
                }
            val received = (result and 0xffffffffL).toInt()
            val code = ((result shr 32) and 0xffffL).toInt()
            if (received == 0 && code != 0) {
                if (code == Qn.ENOSYS && receiveMode != Qn.IO_ONE && !retried) {
                    // No batched receive here: one datagram per call from now on.
                    retried = true
                    receiveMode = Qn.IO_ONE
                    receiveCoalesced = false
                    capability = capabilityNow(socket)
                    continue
                }
                return resultOfError(code)
            }
            // The kernel forgets an error once it told it, and nothing makes the socket readable for it again.
            if (code != 0) putAside = resultOfError(code)
            return filled(into, receiveRecords, received, slot, asked, result and Qn.RESULT_BACKLOG != 0L)
        }
    }

    private fun resultOfError(code: Int): ReceiveResult =
        refusalOfQnetRead(code).asReceiveResult(
            when (val peering = spec.peering) {
                is Peering.OnePeer -> peering.peer
                Peering.AnyPeer -> PeerKey.Unknown
            },
        )

    private fun filled(
        into: ReceiveRecords,
        scratch: Scratch,
        received: Int,
        slot: Int,
        asked: Int,
        backlogged: Boolean,
    ): ReceiveResult {
        var got = 0
        var cut = 0
        val port = socket.local.port
        for (i in 0 until received) {
            val record = i * Qn.RECV_RECORD
            val word = scratch.getInt(record + Qn.RECV_OUTCOME)
            if (word and Qn.RECV_OUTCOME_MASK == Qn.RECV_TRUNCATED) {
                into.truncated(
                    familyOf(scratch.getInt(record + Qn.RECV_FROM)),
                    scratch.getInt(record + Qn.RECV_FROM + 4),
                    scratch.getLong(record + Qn.RECV_FROM + 8),
                    scratch.getLong(record + Qn.RECV_FROM + 16),
                    scratch.getInt(record + Qn.RECV_FROM + Qn.ADDRESS_SCOPE),
                )
                cut++
                continue
            }
            into.fill(got, i * slot, scratch.getInt(record + Qn.RECV_LENGTH))
            into.from(
                got,
                familyOf(scratch.getInt(record + Qn.RECV_FROM)),
                scratch.getInt(record + Qn.RECV_FROM + 4),
                scratch.getLong(record + Qn.RECV_FROM + 8),
                scratch.getLong(record + Qn.RECV_FROM + 16),
                scratch.getInt(record + Qn.RECV_FROM + Qn.ADDRESS_SCOPE),
            )
            val family = familyOf(scratch.getInt(record + Qn.RECV_DEST))
            if (family != PeerFamily.Unknown) {
                val hi = scratch.getLong(record + Qn.RECV_DEST + 8)
                val lo = scratch.getLong(record + Qn.RECV_DEST + 16)
                val scope = scratch.getInt(record + Qn.RECV_DEST + Qn.ADDRESS_SCOPE)
                if (isGroupAddress(family, hi, lo)) {
                    into.group(got, family, port, hi, lo, scope)
                } else {
                    into.arrivedOn(got, family, port, hi, lo, scope)
                }
            }
            val via = scratch.getInt(record + Qn.RECV_VIA)
            if (via > 0) into.via(got, Via.of(InterfaceIndex(via.toLong())))
            val hops = scratch.getInt(record + Qn.RECV_HOPS)
            if (hops >= 0) into.hopLimit(got, HopLimit.of(hops))
            if (word and Qn.RECV_ECN_REPORTED != 0) into.mark(got, Ecn.entries[(word shr Qn.RECV_ECN_SHIFT) and 3])
            got++
        }
        if (got + cut == 0) return ReceiveResult.Empty
        if (putAside !== ReceiveResult.Empty) return results.backlog(got)
        // A full read means the socket may hold more; a coalescing read says so itself.
        return if (backlogged || (!receiveCoalesced && received == asked)) results.backlog(got) else results.got(got)
    }

    override fun forget(peer: PeerKey) = Unit

    // ------------------------------------------------------------------------------------------------------- the socket

    /** Where a loop watches the socket, the loop releases it when it lets go: a machine that hears that its link is gone finds the port free. */
    override fun close(): LinkClosed =
        when (handoff.closeAndExit()) {
            LastOutHandoff.Shut.AlreadyClosed -> LinkClosed.Closed
            LastOutHandoff.Shut.LastOut -> release()
            LastOutHandoff.Shut.OthersInside -> {
                seat.linkClosed()
                LinkClosed.Closed
            }
        }

    override fun seated(seat: LinkSeat): Seating {
        if (handoff.enter() === LastOutHandoff.Admission.Refused) return Seating.LinkClosed
        this.seat = seat
        if (!handoff.closed) return Seating.Taken
        // A close on another thread may have looked for the seat before it was there.
        unseated()
        return Seating.LinkClosed
    }

    override fun unseated() {
        seat = LinkSeat.Nobody
        leave()
    }

    /** One party out: the last one out releases the socket. */
    private fun leave() {
        if (handoff.exit() === LastOutHandoff.Departure.LastOut) release()
    }

    /** Closes the descriptor if it is still open and frees the scratch, once: by whichever party is last out. */
    private fun release(): LinkClosed {
        val closed = if (descriptorOpen) calls.close(socket.fd) else 0
        descriptorOpen = false
        sendRecords.free()
        receiveRecords.free()
        return if (closed < 0) LinkClosed.Failed(refusalOfQnet(-closed, 0).forClose()) else LinkClosed.Closed
    }

    /**
     * Replaces the socket with a new one on the same address, as a socket re-opened on another network: a new [PathEpoch]. The old
     * socket goes first, because the new one binds the same port; when no new one can be opened the link is closed. The loop calls it
     * with the descriptor out of its poller; a loop of many links is told ([LinkSeat]). It is a party in the link like a send or a receive: a [close] from another thread that
     * comes meanwhile waits for it to be out, and so never meets the descriptor number it closed and the process may have reused.
     */
    fun reopen(): Reopened {
        val held = handoff
        if (held.enter() === LastOutHandoff.Admission.Refused) return Reopened.LinkClosed
        try {
            seat.socketLeaves()
            calls.close(socket.fd)
            descriptorOpen = false
            return when (val made = makeSocket(calls, factory, spec, spec.bind.heldAt(socket.local))) {
                is MadeSocket.Failed -> {
                    // No socket to carry on with: the link is closed, and whoever is last out frees the scratch.
                    if (held.close() === LastOutHandoff.Closing.Admitted) {
                        seat.linkClosed()
                        held.exit()
                    }
                    Reopened.Refused(made.refusal.forOpen())
                }
                is MadeSocket.Ready -> {
                    socket = made
                    descriptorOpen = true
                    waits = LinkWaits.Readiness(made.fd)
                    memberships.rejoin()
                    chooseBatching()
                    putAside = ReceiveResult.Empty
                    limit.reopened()
                    pathEpoch = pathEpoch.next()
                    sendWait = SendWait.Open
                    seat.socketCame()
                    Reopened.SameEndpoint
                }
            }
        } finally {
            leave()
        }
    }

    val isClosed: Boolean get() = handoff.closed

    /** Joins and leaves of this link's socket: a party in the link like a send, so it never meets a descriptor that was closed. */
    val groups: LinkGroups
        get() = if (spec.bind is LinkBind.Group) memberships else LinkGroups.None

    private val memberships =
        Memberships(
            spec.bind.address().family,
            object : GroupSocket {
                override fun join(membership: Membership) = changeGroup(Qn.GROUP_JOIN, membership)

                override fun leave(membership: Membership) = changeGroup(Qn.GROUP_LEAVE, membership)
            },
        )

    private fun changeGroup(
        change: Int,
        membership: Membership,
    ): GroupChange {
        if (handoff.enter() === LastOutHandoff.Admission.Refused) return GroupChange.NotAGroupLink
        val block = Scratch.of(factory, 2 * GROUP_ADDRESS_ROOM)
        try {
            block.putKey(0, membership.group)
            val from =
                when (val source = membership.source) {
                    GroupSource.Any -> 0L
                    is GroupSource.Only -> {
                        block.putKey(GROUP_ADDRESS_ROOM, source.sender)
                        block.address + GROUP_ADDRESS_ROOM
                    }
                }
            val index = membership.via.fold(known = { it.value.toInt() }, unknown = { 0 })
            val answer = calls.group(socket.fd, change, block.address, from, index)
            return if (answer == 0) GroupChange.Done else GroupChange.Refused(refusalOfGroup(-answer, change))
        } finally {
            block.free()
            leave()
        }
    }

    /** The limit the kernel's "message too long" of a datagram of [attempted] bytes may name. */
    private fun refusedLimit(attempted: Int): Int = refusedLimitBytes(spec.fragmentation, attempted, limit.refused(socket.local, attempted))

    private companion object {
        const val MIN_RECORDS = 16
        const val MAX_BATCH = 64
        const val DSCP_SHIFT = 2

        /** Room for one address record, aligned for the next. */
        const val GROUP_ADDRESS_ROOM = 32
    }
}

/** A batched call outside the platform's public SDK (macOS's sendmsg_x and recvmsg_x) is not used when the spec allows public calls only. */
private fun MadeSocket.Ready.batches(spec: LinkSpec): Boolean =
    hasMulti && spec.batching != UdpBatching.OneDatagramPerCall && !(usesPrivateCalls && spec.batching == UdpBatching.PublicCallsOnly)

/** Whether the kernel cuts a group of equal datagrams for this socket (`UDP_SEGMENT`). */
private fun MadeSocket.Ready.cutsSegments(spec: LinkSpec): Boolean =
    batches(spec) && hasSegments && spec.batching != UdpBatching.WithoutSegments

/** What a socket opened as [spec] tells and obeys, from what its kernel agreed to report and from what no kernel takes per datagram. */
private fun infoOf(
    socket: MadeSocket.Ready,
    spec: LinkSpec,
): LinkInfo {
    var tells = EntrySet.none<LinkTells>()
    if (socket.tells and Qn.TELL_ARRIVAL != 0) tells = tells + LinkTells.ArrivalAddress + LinkTells.ArrivalInterface + LinkTells.Group
    if (socket.tells and Qn.TELL_MARK != 0) tells += LinkTells.Mark
    if (socket.tells and Qn.TELL_HOPS != 0) tells += LinkTells.HopLimit
    var honours =
        EntrySet.of(
            LinkHonours.Mark,
            LinkHonours.Dscp,
            LinkHonours.Via,
            LinkHonours.GroupVia,
        )
    // An IPv4 datagram of a dual-stack socket has no hop limit of its own on Darwin (qnet_udp.c, qn_darwin_before).
    val hopsForEach = !(socket.isDarwin && socket.family == 6 && socket.families == LinkFamilies.Both)
    if (hopsForEach) honours = honours + LinkHonours.HopLimit + LinkHonours.GroupHopLimit
    if (socket.source == SendSource.Named) honours += LinkHonours.Source
    if (socket.cutsSegments(spec)) honours += LinkHonours.Segments
    if (socket.fragmentation == FragmentationSaid.PerDatagram) honours += LinkHonours.Fragmentation
    val peer =
        when (val peering = spec.peering) {
            Peering.AnyPeer -> PeerKey.Unknown
            is Peering.OnePeer -> peering.peer
        }
    return LinkInfo
        .Nothing
        .with(LinkFacts.Peer, peer)
        .with(LinkFacts.EarlyRefusal, if (spec.peering is Peering.OnePeer) EarlyRefusal.OnALaterSend else EarlyRefusal.NotGiven)
        .with(LinkFacts.Tells, tells)
        .with(LinkFacts.Honours, honours)
        .with(LinkFacts.Fragmentation, setTo(spec.fragmentation))
        .with(LinkFacts.Families, socket.families)
        .with(LinkFacts.Groups, if (spec.bind is LinkBind.Group) platformGroupReach else LinkGroupReach.NotAGroupLink)
}
