package com.ditchoom.quic.quiche.link

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.ArrivedHopLimit
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.EcnMark
import com.ditchoom.io.datagram.KernelArrival
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.udp.ArrivedOn
import com.ditchoom.quic.quiche.core.udp.BatchCapability
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.ChannelOpened
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.MAX_CACHED_TARGETS
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.Reopened
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.UdpError
import com.ditchoom.quic.quiche.core.udp.reopenedChannel
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.JdkDatagramEngine
import com.ditchoom.udp.Opened
import java.io.IOException
import java.nio.channels.DatagramChannel
import com.ditchoom.udp.Reopened as LinkReopened

/**
 * QUIC's [DatagramBatchIo] over a [DatagramLink]: the same socket, one datagram per call, reached through the one datagram
 * seam every other protocol uses. A test switch selects it ([JdkIoMode.Link]); what ships is [com.ditchoom.quic.quiche.core.udp.NioOneByOne].
 *
 * It copies nothing. A send names the batch's own block and the datagram's place in it; a receive lends the link one of the
 * loop's receive buffers as a one-slot block, so the datagram lands where QUIC reads it. One datagram per call means one link
 * call per datagram, which is what the NIO io does with one channel call.
 *
 * What it does not do: a second socket beside the carrying one (migration probes) and a server's sibling sockets: the link
 * has one socket per link, so [openBeside] answers [Beside.Unsupported] and a datagram addressed to another socket's ticket is
 * taken and goes nowhere, as the interface says of a socket this io does not hold.
 *
 * Sends from several lanes at once are serialized here: a link is used by one thread at a time, and the lanes of one socket are not.
 */
@LoopOnly
@OptIn(InternalIoApi::class, InternalDatagramLoopApi::class)
internal class LinkBatchIo(
    private val opened: Opened.Link,
    private val maxCachedPeers: Int = MAX_CACHED_TARGETS,
) : DatagramBatchIo {
    private val link: DatagramLink = opened.link
    override val capability: BatchCapability = BatchCapability.OneByOne

    private val sendLock = Any()

    private val sendRecords = OneRecord()
    private val slot = OneSlot()
    private val peers = HashMap<PathKey, PeerKey>()
    private val paths = HashMap<PeerKey, PathKey>()

    /** The channel in use now: the link's wait names it, and [reopen] replaces it. */
    val channel: DatagramChannel
        get() = (link.waits as LinkWaits.Channel).channel.channel() as DatagramChannel

    override fun send(batch: SendBatch): SendBatchResult =
        synchronized(sendLock) {
            val memory = batch.storage.owner
            for (n in 0 until batch.pending) {
                // The second socket is not held here: its datagrams are taken and go nowhere.
                if (batch.socketOf(n) != SocketTicket.FIRST) continue
                val target =
                    when (val to = batch.targetOf(n)) {
                        is SendTarget.ConnectedPeer -> PeerKey.Unknown
                        is SendTarget.ServerReply -> peerOf(to.to)
                    }
                sendRecords.set(memory, batch.offsetOf(n), batch.lengthOf(n), target)
                when (val result = link.send(sendRecords)) {
                    is SendResult.Refused -> return SendBatchResult.Partial(n, udpErrorOf(result.refusal))
                    is SendResult.Took ->
                        when (val outcome = sendRecords.outcome) {
                            RecordOutcome.Sent -> datagramsSent.incrementAndGet()
                            RecordOutcome.WouldBlock -> return SendBatchResult.Partial(n, UdpError.WouldBlock)
                            is RecordOutcome.Refused -> return SendBatchResult.Partial(n, udpErrorOf(outcome.reason))
                        }
                }
            }
            SendBatchResult.AllTaken
        }

    override fun receive(into: ReceiveBatch): ReceiveBatchResult {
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
                return if (got > 0) ReceiveBatchResult.Got else ReceiveBatchResult.Failed(udpErrorOf(result.refusal))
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
            into.received(buffer, slot.length, pathOf(slot.peer), ArrivedOn.Unreported)
            datagramsReceived.incrementAndGet()
            got++
        }
        return if (got + cut > 0) ReceiveBatchResult.Got else ReceiveBatchResult.Nothing
    }

    override fun probe(): SocketProbe = if (channel.isOpen) SocketProbe.Open else SocketProbe.Closed

    override fun reopen(): Reopened =
        when (val result = opened.paths.reopen()) {
            LinkReopened.SameEndpoint -> Reopened.SameEndpoint
            is LinkReopened.Refused -> Reopened.Refused(Thrown(IOException("the link could not re-open: ${result.refusal}")))
        }

    override fun close(): SocketClosed {
        link.close()
        return SocketClosed
    }

    companion object {
        /** Datagrams every [LinkBatchIo] of this process sent and received: what a test reads to see its lane really ran on a link. */
        val datagramsSent =
            java.util.concurrent.atomic
                .AtomicLong()
        val datagramsReceived =
            java.util.concurrent.atomic
                .AtomicLong()
    }

    private fun peerOf(path: PathKey): PeerKey {
        val known = peers[path]
        if (known != null) return known
        if (peers.size >= maxCachedPeers) peers.clear()
        val made =
            when (path.family) {
                4 -> PeerKey.v4(path.port, path.lo)
                6 -> PeerKey.v6(path.port, path.hi, path.lo)
                else -> PeerKey.Unknown
            }
        peers[path] = made
        return made
    }

    private fun pathOf(peer: PeerKey): PathKey {
        val known = paths[peer]
        if (known != null) return known
        if (paths.size >= maxCachedPeers) paths.clear()
        val made =
            when (peer.family) {
                PeerFamily.V4 -> PathKey(family = 4, port = peer.port, hi = 0L, lo = peer.lo)
                PeerFamily.V6 -> PathKey(family = 6, port = peer.port, hi = peer.hi, lo = peer.lo)
                PeerFamily.Unknown -> PathKey(family = 0, port = peer.port, hi = 0L, lo = 0L)
            }
        paths[peer] = made
        return made
    }
}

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
        else -> UdpError.Unnamed(Thrown(IOException("the link refused: $refusal")))
    }

/** QUIC's io over a link on [channel], which QUIC opened with its own pin, DF and buffer policy; a re-open keeps that policy. */
@OptIn(InternalDatagramLoopApi::class)
internal fun linkOver(
    channel: DatagramChannel,
    maxCachedPeers: Int,
): LinkBatchIo =
    LinkBatchIo(
        JdkDatagramEngine().adopt(channel) { old ->
            when (val fresh = reopenedChannel(old)) {
                is ChannelOpened.Channel -> fresh.channel
                // The link's engine takes a failed replacement as the end of its socket: the old channel goes with it.
                is ChannelOpened.Kept -> {
                    old.close()
                    throw IOException("the socket could not be re-opened", fresh.thrown.throwable)
                }
                is ChannelOpened.Refused -> throw IOException("the socket could not be re-opened", fresh.thrown.throwable)
            }
        },
        maxCachedPeers,
    )
