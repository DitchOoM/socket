@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.EarlyRefusal
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.EntrySet
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkFacts
import com.ditchoom.io.datagram.LinkHonours
import com.ditchoom.io.datagram.LinkInfo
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
import com.ditchoom.io.datagram.SendMark
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.SendWait
import com.ditchoom.io.datagram.toEcn
import com.ditchoom.udp.qnet.QN_ENOSYS
import com.ditchoom.udp.qnet.QN_GRO_MAX_DATAGRAMS
import com.ditchoom.udp.qnet.QN_IO_MULTI
import com.ditchoom.udp.qnet.QN_IO_ONE
import com.ditchoom.udp.qnet.QN_IO_SEGMENT
import com.ditchoom.udp.qnet.QN_RECV_ECN_REPORTED
import com.ditchoom.udp.qnet.QN_RECV_ECN_SHIFT
import com.ditchoom.udp.qnet.QN_RECV_OUTCOME
import com.ditchoom.udp.qnet.QN_RECV_OUTCOME_MASK
import com.ditchoom.udp.qnet.QN_RECV_RECORD
import com.ditchoom.udp.qnet.QN_RECV_TRUNCATED
import com.ditchoom.udp.qnet.QN_RESULT_BACKLOG
import com.ditchoom.udp.qnet.QN_RESULT_SEGMENT_REFUSED
import com.ditchoom.udp.qnet.QN_SEND_ECN
import com.ditchoom.udp.qnet.QN_SEND_ECN_MAPPED
import com.ditchoom.udp.qnet.QN_SEND_RECORD
import com.ditchoom.udp.qnet.QN_SEND_SOURCE
import com.ditchoom.udp.qnet.QN_SOURCE_BOUND
import com.ditchoom.udp.qnet.QN_SOURCE_CONNECTED
import com.ditchoom.udp.qnet.QN_SOURCE_NAMED
import com.ditchoom.udp.qnet.QN_SOURCE_SHIFT
import com.ditchoom.udp.qnet.qn_close
import com.ditchoom.udp.qnet.qn_udp_recv
import com.ditchoom.udp.qnet.qn_udp_recv_coalesced
import com.ditchoom.udp.qnet.qn_udp_send
import kotlinx.cinterop.ExperimentalForeignApi
import kotlin.concurrent.Volatile

/**
 * One Linux datagram socket as a [DatagramLink], over qnet: up to a batch of datagrams per system call in each direction
 * (`sendmmsg`, `UDP_SEGMENT`, `recvmmsg`, `UDP_GRO`) as far as the kernel and [UdpBatching] allow, sent from and received into
 * the one block of memory the caller lends, with no copy.
 *
 * Its [waits] is the descriptor ([LinkWaits.Readiness]) for the loop's epoll, and a send the socket would not take is a
 * [RecordOutcome.WouldBlock] that sets [sendWait] to [SendWait.SocketFull], so the loop waits for the socket to take writes
 * ([RoomWake.Signalled]). "No buffer space" from the interface queue is a [RecordOutcome.NoBuffers] and [SendWait.QueueFull]: the
 * socket takes writes at once, so the host asks again on its own timer.
 *
 * Per datagram this makes nothing: records are written into native memory made once, a sender's [PeerKey] is found in a table
 * of the keys made before, and the results are objects made once per count. A refusal of a peer makes the objects that say why.
 *
 * Any thread may [close]; the descriptor is released by whichever party is last out ([LastOutHandoff]), so a call never meets
 * a descriptor number the process has reused. Everything else is one thread at a time, the loop's.
 */
internal class PosixDatagramLink(
    first: MadeSocket.Ready,
    private val spec: LinkSpec,
    private val factory: BufferFactory,
    maxCachedPeers: Int,
) : DatagramLink {
    override val info: LinkInfo =
        LinkInfo
            .Builder()
            .put(LinkFacts.EarlyRefusal, EarlyRefusal.OnALaterSend)
            .put(LinkFacts.Tells, EntrySet.of(LinkTells.ArrivalAddress, LinkTells.Mark))
            .put(LinkFacts.Honours, EntrySet.of(LinkHonours.Source, LinkHonours.Mark))
            .build()

    private var socket: MadeSocket.Ready = first

    // False between a re-open closing the old descriptor and the new one being made, and after the last party released it: so a
    // descriptor is closed once, and never by the number the process may have given to another socket. Read and written only by a
    // party inside the link, or the one that is last out, which the handoff orders.
    private var descriptorOpen = true

    @Volatile private var handoff = LastOutHandoff()

    private val connected = spec.peering is Peering.OnePeer

    // The kernel reaches an IPv4 peer over this IPv6 socket as IPv4-mapped: an ECN mark then rides IP_TOS, not IPV6_TCLASS.
    private val connectedMapped = (spec.peering as? Peering.OnePeer)?.peer?.family == PeerFamily.V4 && first.family == 6

    private var sendMode = QN_IO_ONE
    private var receiveMode = QN_IO_ONE
    private var receiveCoalesced = false

    override var capability: LinkCapability = LinkCapability(SendBatching.OneByOne, ReceiveBatching.OneByOne)
        private set

    override var waits: LinkWaits = LinkWaits.Readiness(first.fd)
        private set

    override val roomWake: RoomWake = RoomWake.Signalled

    override var sendWait: SendWait = SendWait.Open
        private set

    override var pathEpoch: PathEpoch = PathEpoch.First
        private set

    private var mtu: PayloadLimit = limitOf(first.local)

    private var sendRecords = Scratch.of(factory, MIN_RECORDS * QN_SEND_RECORD)
    private var receiveRecords = Scratch.of(factory, MIN_RECORDS * QN_RECV_RECORD)

    private var gots = emptyArray<ReceiveResult>()
    private var backlogs = emptyArray<ReceiveResult>()
    private var tooks = emptyArray<SendResult>()

    init {
        chooseBatching()
    }

    /** The newest batching the kernel offered when this socket opened and the spec allows, the first time and again after a re-open. */
    private fun chooseBatching() {
        val s = socket
        val allowed = spec.batching
        val multi = s.hasMulti && allowed != UdpBatching.OneDatagramPerCall
        val segments = multi && s.hasSegments && allowed != UdpBatching.WithoutSegments
        sendMode =
            if (segments) {
                QN_IO_SEGMENT
            } else if (multi) {
                QN_IO_MULTI
            } else {
                QN_IO_ONE
            }
        receiveCoalesced = multi && s.groOn
        receiveMode = if (multi) QN_IO_MULTI else QN_IO_ONE
        capability = capabilityNow(s)
    }

    private fun capabilityNow(s: MadeSocket.Ready): LinkCapability {
        val send =
            when (sendMode) {
                QN_IO_SEGMENT -> SendBatching.Segmented(MAX_BATCH, s.segmentCeiling)
                QN_IO_MULTI -> SendBatching.Multi(MAX_BATCH)
                else -> SendBatching.OneByOne
            }
        val receive =
            when {
                receiveCoalesced -> ReceiveBatching.Coalesced(QN_GRO_MAX_DATAGRAMS)
                receiveMode == QN_IO_MULTI -> ReceiveBatching.Multi(MAX_BATCH)
                else -> ReceiveBatching.OneByOne
            }
        return LinkCapability(send, receive)
    }

    override fun maxPayload(peer: PeerKey): PayloadLimit = mtu

    // ------------------------------------------------------------------------------------------------------------- send

    override fun send(records: SendRecords): SendResult {
        if (handoff.enter() === LastOutHandoff.Admission.Refused) return SendResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        val result = sendAdmitted(records)
        leave()
        return result
    }

    private fun sendAdmitted(records: SendRecords): SendResult {
        val count = records.count
        if (count == 0) return took(0)
        val memory =
            (
                records.memory.nativeMemoryAccess ?: return SendResult.Refused(
                    DatagramRefusal.LinkRefusal.Broken.Invalid,
                )
            ).nativeAddress
        var marked = false
        for (i in 0 until count) if (records.options(i).mark() != SendMark.NotEct) marked = true
        var at = 0
        while (at < count) {
            if (!addressable(records, at)) {
                // A key that names no address cannot be sent to: that record is refused, the others go on.
                records.settle(at, unaddressable)
                at++
                continue
            }
            val first = records.offset(at)
            // A run of records at one stride is one call; the ring's wrap, and a record with no address, end it.
            var run = 1
            var stride = 0
            if (at + 1 < count && addressable(records, at + 1)) {
                stride = records.offset(at + 1) - first
                if (stride > 0) {
                    run = 2
                    while (at + run < count &&
                        addressable(records, at + run) &&
                        records.offset(at + run) - records.offset(at + run - 1) == stride
                    ) {
                        run++
                    }
                } else {
                    stride = 0
                }
            }
            if (run * QN_SEND_RECORD > sendRecords.bytes) sendRecords = sendRecords.grown(factory, run * QN_SEND_RECORD)
            val room = sendRecords.address
            for (k in 0 until run) writeSendRecord(sendRecords, k * QN_SEND_RECORD, records, at + k, marked)
            val result =
                qn_udp_send(
                    socket.fd,
                    socket.family,
                    sendModeWord(marked),
                    memory + first,
                    stride,
                    room,
                    run,
                    socket.segmentCeiling,
                )
            val taken = (result and 0xffffffffL).toInt()
            val code = ((result shr 32) and 0xffffL).toInt()
            if (result and QN_RESULT_SEGMENT_REFUSED != 0L) stepSendDown(QN_IO_MULTI)
            if (taken > 0) sendWait = SendWait.Open
            for (k in 0 until taken) records.settle(at + k, RecordOutcome.Sent)
            at += taken
            if (code == 0) continue
            // The record at [at] is the one the kernel refused.
            if (code == QN_ENOSYS && sendMode != QN_IO_ONE) {
                // The kernel (or a filter) has no batched send: one datagram per call from now on, and this record again.
                stepSendDown(QN_IO_ONE)
                continue
            }
            when (val refusal = refusalOfQnet(code, refusedLimit(records.length(at)))) {
                DatagramRefusal.NotNow.WouldBlock -> {
                    sendWait = SendWait.SocketFull
                    records.settle(at, RecordOutcome.WouldBlock)
                    return took(at)
                }
                // The interface queue is full though the socket takes writes: a wait for writability would end at once, so the host's timer is the wait.
                DatagramRefusal.NotNow.NoBuffers -> {
                    sendWait = SendWait.QueueFull
                    records.settle(at, RecordOutcome.NoBuffers)
                    return took(at)
                }
                is DatagramRefusal.PeerRefusal -> {
                    records.settle(at, RecordOutcome.Refused(refusal))
                    at++
                    sendWait = SendWait.Open
                }
                else -> return if (at == 0) SendResult.Refused(refusal.forPass()) else took(at)
            }
        }
        return took(count)
    }

    // An unconnected record is addressable when its key names an address this socket can reach: an IPv6 key is out of reach of a socket
    // of IPv4 (the kernel would answer EAFNOSUPPORT, a refusal of that peer and not of the socket).
    private fun addressable(
        records: SendRecords,
        index: Int,
    ): Boolean {
        if (connected) return true
        val family = records.target(index).family
        return family == PeerFamily.V4 || (family == PeerFamily.V6 && socket.family == 6)
    }

    private val unaddressable = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Host)

    private fun sendModeWord(marked: Boolean): Int {
        val source =
            when {
                connected -> QN_SOURCE_CONNECTED
                socket.local.isWildcard() -> QN_SOURCE_NAMED
                else -> QN_SOURCE_BOUND
            }
        var word = sendMode or (source shl QN_SOURCE_SHIFT)
        if (marked) word = word or QN_SEND_ECN or (if (connectedMapped) QN_SEND_ECN_MAPPED else 0)
        return word
    }

    private fun writeSendRecord(
        room: Scratch,
        at: Int,
        records: SendRecords,
        index: Int,
        marked: Boolean,
    ) {
        room.putInt(at, records.length(index))
        room.putInt(at + 4, if (marked) ecnCodepoint(records.options(index).mark().toEcn()) else 0)
        if (connected) room.putKey(at + 8, PeerKey.Unknown) else room.putKey(at + 8, records.target(index))
        room.putKey(at + QN_SEND_SOURCE, records.source(index))
    }

    private fun ecnCodepoint(mark: Ecn): Int =
        when (mark) {
            Ecn.NotEct, Ecn.Unknown -> 0
            Ecn.Ect1 -> 1
            Ecn.Ect0 -> 2
            Ecn.Ce -> 3
        }

    private fun stepSendDown(to: Int) {
        sendMode = to
        capability = capabilityNow(socket)
    }

    private fun took(count: Int): SendResult {
        if (count >= tooks.size) tooks = Array<SendResult>(maxOf(count + 1, tooks.size * 2)) { SendResult.Took(it) }
        return tooks[count]
    }

    // --------------------------------------------------------------------------------------------------------- receive

    override fun receive(into: ReceiveRecords): ReceiveResult {
        if (handoff.enter() === LastOutHandoff.Admission.Refused) return ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        val result = receiveAdmitted(into)
        leave()
        return result
    }

    private fun receiveAdmitted(into: ReceiveRecords): ReceiveResult {
        val memory =
            (
                into.memory.nativeMemoryAccess ?: return ReceiveResult.Refused(
                    DatagramRefusal.LinkRefusal.Broken.Invalid,
                )
            ).nativeAddress
        val asked = minOf(into.capacity, MAX_BATCH)
        val slot = into.slotBytes
        var retried = false
        while (true) {
            if (asked * QN_RECV_RECORD > receiveRecords.bytes) receiveRecords = receiveRecords.grown(factory, asked * QN_RECV_RECORD)
            val room = receiveRecords.address
            for (i in 0 until asked) receiveRecords.putLong(i * QN_RECV_RECORD, memory + i.toLong() * slot)
            val result =
                if (receiveCoalesced) {
                    qn_udp_recv_coalesced(socket.fd, room, asked, slot)
                } else {
                    qn_udp_recv(socket.fd, receiveMode, room, asked, slot)
                }
            val received = (result and 0xffffffffL).toInt()
            val code = ((result shr 32) and 0xffffL).toInt()
            if (received == 0 && code != 0) {
                if (code == QN_ENOSYS && receiveMode != QN_IO_ONE && !retried) {
                    // No batched receive here: one datagram per call from now on.
                    retried = true
                    receiveMode = QN_IO_ONE
                    receiveCoalesced = false
                    capability = capabilityNow(socket)
                    continue
                }
                return when (val refusal = refusalOfQnet(code, 0)) {
                    DatagramRefusal.LinkRefusal.Closed -> ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Closed)
                    // An ICMP error an earlier send to the connected peer drew: a hint about that one peer, which the host tells the
                    // machine. A socket not connected to one peer cannot say whose it was, and this read carries nothing.
                    DatagramRefusal.PeerRefusal.Unreachable.Port -> peerRefusedOrEmpty(DatagramRefusal.PeerRefusal.Unreachable.Port)
                    DatagramRefusal.PeerRefusal.Unreachable.Host -> peerRefusedOrEmpty(DatagramRefusal.PeerRefusal.Unreachable.Host)
                    DatagramRefusal.LinkRefusal.NetworkGone -> ReceiveResult.Empty
                    else -> ReceiveResult.Refused(refusal.forPass())
                }
            }
            return filled(into, receiveRecords, received, slot, asked, result and QN_RESULT_BACKLOG != 0L)
        }
    }

    private fun peerRefusedOrEmpty(why: DatagramRefusal.PeerRefusal): ReceiveResult =
        when (val peering = spec.peering) {
            is Peering.OnePeer -> ReceiveResult.PeerRefused(peering.peer, why)
            else -> ReceiveResult.Empty
        }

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
            val record = i * QN_RECV_RECORD
            val word = scratch.getInt(record + QN_RECV_OUTCOME)
            if (word and QN_RECV_OUTCOME_MASK == QN_RECV_TRUNCATED) {
                into.truncated()
                cut++
                continue
            }
            val length = scratch.getInt(record + 8)
            into.fill(got, i * slot, length)
            into.from(
                got,
                familyOf(scratch.getInt(record + 16)),
                scratch.getInt(record + 20),
                scratch.getLong(record + 24),
                scratch.getLong(record + 32),
                0,
            )
            val destinationFamily = scratch.getInt(record + RECORD_DESTINATION)
            if (destinationFamily != 0) {
                into.arrivedOn(
                    got,
                    familyOf(destinationFamily),
                    port,
                    scratch.getLong(record + RECORD_DESTINATION + 8),
                    scratch.getLong(record + RECORD_DESTINATION + 16),
                    0,
                )
            }
            if (word and QN_RECV_ECN_REPORTED != 0) into.mark(got, Ecn.entries[(word shr QN_RECV_ECN_SHIFT) and 3])
            got++
        }
        if (got + cut == 0) return ReceiveResult.Empty
        // A full read means the socket may hold more; a coalescing read says so itself.
        return resultOf(got, backlogged || (!receiveCoalesced && received == asked))
    }

    private fun resultOf(
        count: Int,
        backlog: Boolean,
    ): ReceiveResult {
        if (count >= gots.size) {
            val size = maxOf(count + 1, gots.size * 2)
            gots = Array<ReceiveResult>(size) { ReceiveResult.Got(it) }
            backlogs = Array<ReceiveResult>(size) { ReceiveResult.Backlog(it) }
        }
        return if (backlog) backlogs[count] else gots[count]
    }

    override fun forget(peer: PeerKey) = Unit

    // ------------------------------------------------------------------------------------------------------- the socket

    override fun close(): LinkClosed {
        val held = handoff
        if (held.close() === LastOutHandoff.Closing.AlreadyClosed) return LinkClosed.Closed
        return leaving(held) ?: LinkClosed.Closed
    }

    /** One party out: the last one out releases the socket, and that is the only call that says how closing went. */
    private fun leave() {
        leaving(handoff)
    }

    private fun leaving(held: LastOutHandoff): LinkClosed? = if (held.exit() === LastOutHandoff.Departure.LastOut) release() else null

    /** Closes the descriptor if it is still open and frees the scratch, once: by whichever party is last out. */
    private fun release(): LinkClosed {
        val closed = if (descriptorOpen) qn_close(socket.fd) else 0
        descriptorOpen = false
        sendRecords.free()
        receiveRecords.free()
        return if (closed < 0) LinkClosed.Failed(refusalOfQnet(-closed, 0).forClose()) else LinkClosed.Closed
    }

    /**
     * Replaces the socket with a new one on the same address, as a socket re-opened on another network: a new [PathEpoch]. The old
     * socket goes first, because the new one binds the same port; when no new one can be opened the link is closed. The loop calls it
     * with the descriptor out of its poller. It is a party in the link like a send or a receive: a [close] from another thread that
     * comes meanwhile waits for it to be out, and so never meets the descriptor number it closed and the process may have reused.
     */
    fun reopen(): DatagramRefusal? {
        val held = handoff
        if (held.enter() === LastOutHandoff.Admission.Refused) return DatagramRefusal.LinkRefusal.Closed
        qn_close(socket.fd)
        descriptorOpen = false
        val refusal =
            when (val made = makeSocket(spec, socket.local)) {
                is MadeSocket.Failed -> {
                    // No socket to carry on with: the link is closed, and whoever is last out frees the scratch.
                    if (held.close() === LastOutHandoff.Closing.Admitted) held.exit()
                    made.refusal
                }
                is MadeSocket.Ready -> {
                    socket = made
                    descriptorOpen = true
                    waits = LinkWaits.Readiness(made.fd)
                    chooseBatching()
                    mtu = limitOf(made.local)
                    pathEpoch = pathEpoch.next()
                    sendWait = SendWait.Open
                    null
                }
            }
        leave()
        return refusal
    }

    val isClosed: Boolean get() = handoff.closed

    /** The kernel's "message too long" of a datagram of [attempted] bytes: the limit it may name, read now, and the link's limit stepped down to it. */
    private fun refusedLimit(attempted: Int): Int {
        val now = limitOf(socket.local)
        mtu = mtu.steppedDownTo(now)
        return refusedLimitBytes(spec.fragmentation, attempted, now)
    }

    private companion object {
        const val MIN_RECORDS = 16
        const val MAX_BATCH = 64
        const val RECORD_DESTINATION = 40

        fun PeerKey.isWildcard(): Boolean = hi == 0L && lo == 0L

        fun limitOf(local: PeerKey): PayloadLimit = payloadLimitOf(local)
    }
}

/**
 * Native memory a link keeps for its records, from the injected factory. Replaced by a larger block when a pass needs more, which
 * happens until the biggest pass has been seen and never after.
 */
internal class Scratch private constructor(
    private val buffer: PlatformBuffer,
    val address: Long,
    val bytes: Int,
) {
    /** A larger block, made before this one is given back: the one that holds at least [needed] bytes. */
    fun grown(
        factory: BufferFactory,
        needed: Int,
    ): Scratch {
        val next = of(factory, maxOf(needed, bytes * 2))
        free()
        return next
    }

    fun free() = buffer.freeNativeMemory()

    // The records' integers and addresses at an offset of this block: the one set of accessors, in QnetRecords.
    fun putInt(
        at: Int,
        value: Int,
    ) = putInt(address + at, value)

    fun getInt(at: Int): Int = getInt(address + at)

    fun putLong(
        at: Int,
        value: Long,
    ) = putLong(address + at, value)

    fun getLong(at: Int): Long = getLong(address + at)

    /** Writes [key] as the address record at [at]; a key of no family is the record of no address. */
    fun putKey(
        at: Int,
        key: PeerKey,
    ) = putKey(address + at, key)

    companion object {
        fun of(
            factory: BufferFactory,
            bytes: Int,
        ): Scratch {
            val buffer = factory.allocate(bytes.bytes)
            val address =
                buffer.nativeMemoryAccess?.nativeAddress ?: run {
                    buffer.freeNativeMemory()
                    throw UnsupportedMemory()
                }
            return Scratch(buffer, address, bytes)
        }
    }
}
