package com.ditchoom.udp

import com.ditchoom.buffer.BaseJvmBuffer
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.ChannelWait
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.EarlyRefusal
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkFacts
import com.ditchoom.io.datagram.LinkInfo
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PayloadLimit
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
import com.ditchoom.io.datagram.from
import com.ditchoom.io.datagram.receive
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.PortUnreachableException
import java.net.SocketException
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
 * Per datagram this makes one `InetSocketAddress` (the JDK's, on receive), then a map lookup that returns the [PeerKey] made
 * when that sender was first heard: a sender's key is one object for as long as the link remembers it.
 */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class)
internal class JdkDatagramLink(
    initial: DatagramChannel,
    /** Closes the channel it is given and opens its replacement on the same address; it may throw [IOException]. */
    private val reopening: (DatagramChannel) -> DatagramChannel,
    private val connected: Boolean,
    private val factory: BufferFactory,
    private val maxCachedPeers: Int,
    private val fragmentation: Fragmentation = Fragmentation.Allowed,
) : DatagramLink {
    // Windows reports a connected socket's ICMP port-unreachable only on a read; Linux, macOS and Android raise it on the next send.
    override val info: LinkInfo =
        LinkInfo
            .Builder()
            .put(
                LinkFacts.EarlyRefusal,
                when (HostErrnos.current) {
                    HostErrnos.Windows -> EarlyRefusal.OnARead
                    HostErrnos.Linux, HostErrnos.Darwin, HostErrnos.Unknown -> EarlyRefusal.OnALaterSend
                },
            ).build()

    @Volatile private var channel: DatagramChannel = initial

    @Volatile private var closed = false

    override val capability = LinkCapability(SendBatching.OneByOne, ReceiveBatching.OneByOne)
    override val waits: LinkWaits = LinkWaits.Channel(ChannelWait { channel })
    override val roomWake: RoomWake = RoomWake.Signalled

    override var sendWait: SendWait = SendWait.Open
        private set

    override var pathEpoch: PathEpoch = PathEpoch.First
        private set

    // The JDK view of each block the caller lent, made once per block: a caller that lends a pool's buffers one at a time costs no view per call.
    private val sendViews = java.util.IdentityHashMap<PlatformBuffer, ByteBuffer>()
    private val receiveViews = java.util.IdentityHashMap<PlatformBuffer, ByteBuffer>()

    // A slot's worth and a byte, for the last slot of a pass, which has no byte after it to tell a cut datagram by.
    // Taken from the factory, so given back to it: when a larger one replaces it, and by whichever party is last out of a closed link.
    private var tail: Tail = Tail.None
    private val handoff = LastOutHandoff()
    private var gots = emptyArray<ReceiveResult>()
    private var backlogs = emptyArray<ReceiveResult>()
    private var tooks = emptyArray<SendResult>()

    private val targets = HashMap<PeerKey, InetSocketAddress>()
    private val senders = HashMap<InetSocketAddress, PeerKey>()

    private var mtu: PayloadLimit = limitOf(initial)

    override fun maxPayload(peer: PeerKey): PayloadLimit = mtu

    override fun send(records: SendRecords): SendResult {
        if (closed) return SendResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        val view = sendViewOf(records.memory) ?: return SendResult.Refused(DatagramRefusal.LinkRefusal.Broken.Invalid)
        val channel = channel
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
            val outcome: RecordOutcome =
                try {
                    val written = if (to == null) channel.write(view) else channel.send(view, to)
                    if (written == 0) return blocked(records, n, SendWait.SocketFull, RecordOutcome.WouldBlock)
                    RecordOutcome.Sent
                } catch (e: UnsupportedAddressTypeException) {
                    // An address of a family this socket cannot reach (an IPv6 target of an IPv4 socket): that peer is refused, the others go on.
                    unaddressable
                } catch (e: IOException) {
                    when (val refusal = refusalOf(e, refusedLimit(records.length(n)))) {
                        DatagramRefusal.NotNow.WouldBlock -> return blocked(records, n, SendWait.SocketFull, RecordOutcome.WouldBlock)
                        DatagramRefusal.NotNow.NoBuffers -> return blocked(records, n, SendWait.QueueFull, RecordOutcome.NoBuffers)
                        is DatagramRefusal.PeerRefusal -> RecordOutcome.Refused(refusal)
                        else -> return refusedAt(n, refusal)
                    }
                }
            sendWait = SendWait.Open
            records.settle(n, outcome)
        }
        return took(records.count)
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
        return took(n)
    }

    /** A refusal of the whole socket at record [n]: the records before it were settled and consumed, and the call says why it stopped. */
    private fun refusedAt(
        n: Int,
        refusal: DatagramRefusal,
    ): SendResult = if (n == 0) SendResult.Refused(refusal.forPass()) else took(n)

    private val unaddressable = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Host)

    private val tooLarge = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.TooLarge.Over(MAX_UDP_PAYLOAD.bytes))

    private fun took(count: Int): SendResult {
        if (count >= tooks.size) tooks = Array<SendResult>(maxOf(count + 1, tooks.size * 2)) { SendResult.Took(it) }
        return tooks[count]
    }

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
        val view = receiveViewOf(into.memory) ?: return ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Broken.Invalid)
        val channel = channel
        val slot = into.slotBytes
        val memoryCapacity = into.memory.capacity
        var got = 0
        var cut = 0
        val buffer: Buffer = view
        while (got + cut < into.capacity) {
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
                    channel.receive(target)
                } catch (e: PortUnreachableException) {
                    // An earlier send to the connected peer drew an ICMP error: a hint about that one peer. Datagrams already read in
                    // this call are delivered first; the error is raised again to nobody (it is consumed), so the next call reads on.
                    if (got + cut > 0 || !connected) break
                    val peer = channel.remoteAddress
                    if (peer !is InetSocketAddress) break
                    return ReceiveResult.PeerRefused(keyOf(peer), DatagramRefusal.PeerRefusal.Unreachable.Port)
                } catch (e: IOException) {
                    if (got + cut > 0) break
                    return ReceiveResult.Refused(refusalOf(e, 0).forPass())
                }
            if (from !is InetSocketAddress) break
            val length = if (roomy) (target as Buffer).position() - offset else (target as Buffer).position()
            if (length > slot) {
                into.truncated()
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
            into.from(got, keyOf(from))
            got++
        }
        if (got + cut == 0) return ReceiveResult.Empty
        val atCapacity = got + cut == into.capacity
        return resultOf(got, atCapacity)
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

    override fun forget(peer: PeerKey) {
        val address = targets.remove(peer)
        if (address != null) senders.remove(address)
    }

    override fun close(): LinkClosed {
        closed = true
        val result =
            try {
                channel.close()
                LinkClosed.Closed
            } catch (e: IOException) {
                LinkClosed.Failed(refusalOf(e, 0).forClose())
            }
        closeHandoff()
        return result
    }

    /** Marks the link closed for receivers; the party that is last out, which may be this one, gives the tail back. */
    private fun closeHandoff() {
        if (handoff.close() === LastOutHandoff.Closing.Admitted) leave(handoff)
    }

    private fun leave(held: LastOutHandoff) {
        if (held.exit() === LastOutHandoff.Departure.LastOut) {
            giveBack(tail)
            tail = Tail.None
        }
    }

    /**
     * Replaces the channel with a new one on the same address, as a socket re-opened on another network: a new [PathEpoch].
     * The old socket goes first, because the new one binds the same port; when no new one can be opened the link is closed.
     */
    fun reopen(): DatagramRefusal? {
        if (closed) return DatagramRefusal.LinkRefusal.Closed
        val fresh =
            try {
                reopening(channel)
            } catch (e: IOException) {
                closed = true
                closeHandoff()
                return refusalOf(e, 0)
            }
        channel = fresh
        mtu = limitOf(fresh)
        pathEpoch = pathEpoch.next()
        sendWait = SendWait.Open
        return null
    }

    val isClosed: Boolean get() = closed

    private fun targetOf(peer: PeerKey): InetSocketAddress? {
        val known = targets[peer]
        if (known != null) return known
        val made = peer.toInetSocketAddress() ?: return null
        if (targets.size >= maxCachedPeers) targets.clear()
        targets[peer] = made
        return made
    }

    /** The key of a sender heard before is the one made the first time; the lookup is by equality, as the JDK makes an address per datagram. */
    private fun keyOf(from: InetSocketAddress): PeerKey {
        val known = senders[from]
        if (known != null) return known
        if (senders.size >= maxCachedPeers) senders.clear()
        val key = from.toPeerKey()
        senders[from] = key
        return key
    }

    /** The system's "message too long" of a datagram of [attempted] bytes: the limit it may name, read now, and the link's limit stepped down to it. */
    private fun refusedLimit(attempted: Int): Int {
        val now = limitOf(channel)
        mtu = mtu.steppedDownTo(now)
        return refusedLimitBytes(fragmentation, attempted, now)
    }

    private fun sendViewOf(memory: PlatformBuffer): ByteBuffer? = viewOf(sendViews, memory)

    private fun receiveViewOf(memory: PlatformBuffer): ByteBuffer? = viewOf(receiveViews, memory)

    private fun viewOf(
        views: java.util.IdentityHashMap<PlatformBuffer, ByteBuffer>,
        memory: PlatformBuffer,
    ): ByteBuffer? {
        val known = views[memory]
        if (known != null) return known
        val made = jdkViewOf(memory) ?: return null
        views[memory] = made
        return made
    }

    private fun tailOf(slot: Int): ByteBuffer {
        val held = tail
        if (held is Tail.Held && held.view.capacity() >= slot + 1) return held.view
        val memory = factory.allocate((slot + 1).bytes)
        val made =
            jdkViewOf(memory) ?: run {
                memory.freeNativeMemory()
                error("the factory's memory is not a JDK buffer")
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

    private fun jdkViewOf(memory: PlatformBuffer): ByteBuffer? {
        val inner = memory.unwrapFully()
        return if (inner is BaseJvmBuffer) inner.byteBuffer.duplicate() else null
    }

    private companion object {
        /** The payload the bound address's interface carries: its MTU less the IP and UDP headers; unknown for a wildcard or an unlisted interface. */
        fun limitOf(channel: DatagramChannel): PayloadLimit =
            try {
                val local = channel.localAddress as? InetSocketAddress
                val address = local?.address
                val mtu = if (address == null || address.isAnyLocalAddress) -1 else NetworkInterface.getByInetAddress(address)?.mtu ?: -1
                val header = if (address is java.net.Inet6Address) IPV6_UDP_HEADER else IPV4_UDP_HEADER
                if (mtu > header) PayloadLimit.of(minOf(mtu - header, MAX_UDP_PAYLOAD)) else PayloadLimit.Unknown
            } catch (unlisted: SocketException) {
                PayloadLimit.Unknown
            } catch (closed: IOException) {
                PayloadLimit.Unknown
            }

        const val IPV4_UDP_HEADER = 28
        const val IPV6_UDP_HEADER = 48
        const val MAX_UDP_PAYLOAD = 65_507
    }
}
