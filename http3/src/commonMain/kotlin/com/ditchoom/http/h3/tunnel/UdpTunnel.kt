@file:OptIn(ExperimentalDatagramApi::class, InternalIoApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.webtransport.DatagramRingReader
import com.ditchoom.http.h3.webtransport.RingOffer
import com.ditchoom.http.h3.webtransport.SessionDatagramRing
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.udp.DatagramCapabilities
import com.ditchoom.udp.DatagramCapability
import com.ditchoom.udp.DatagramSendOptions
import com.ditchoom.udp.OnePeerDatagramChannel

/**
 * A UDP tunnel through a proxy (RFC 9298), as a connected UDP channel: what is sent leaves the proxy as a UDP packet to [target], and what
 * [target] answers is received here. Any protocol that runs over a [OnePeerDatagramChannel] runs over it unchanged, QUIC among them.
 *
 * Datagrams go in QUIC DATAGRAM frames, so they may be lost and reordered as UDP's are, and nothing waits for them: one that finds no room
 * is dropped, and [counts] has it. One larger than [maxPayload] is [com.ditchoom.io.datagram.DatagramDrop.TooBig], never cut. The tunnel
 * sends in DATAGRAM frames alone and never falls back to the stream (RFC 9298 section 6.1).
 *
 * It ends with [close], with its connection, or when the proxy ends it: [awaitEnd] says which.
 */
@ExperimentalHttpApi
public class UdpTunnel internal constructor(
    private val core: UdpTunnelCore,
    private val inbox: TunnelInbox,
    /** What the proxy was asked for. */
    public val target: Dial.HostPort,
    private val clock: Clock,
) : OnePeerDatagramChannel {
    private val reader = DatagramRingReader(inbox.ring)

    /**
     * The target's address when an address was asked for. The proxy resolves a name and does not say what to, so for a name this is a stand-in
     * nothing on the internet has: an address of the discard-only prefix `100::/64` (RFC 6666) and the target's port.
     */
    override val peer: SocketAddress get() = inbox.peer

    /** Unknown: the packets leave from the proxy's address, which it does not say. */
    override val localAddress: LocalAddress get() = LocalAddress.Unknown

    /** Only that a datagram is never fragmented, which the tunnel sees to itself: no other option reaches the target's packets (RFC 9298 section 6.2). */
    override val capabilities: DatagramCapabilities get() = CAPABILITIES

    override val delivery: DatagramDelivery get() = DatagramDelivery.Raw

    /** The largest UDP payload the tunnel carries now; it grows when the connection finds that its path carries more ([awaitRoomFor]). */
    override val maxPayload: ByteCount get() = core.maxPayload

    override val isOpen: Boolean get() = core.isOpen

    /** The datagrams so far. */
    public val counts: UdpTunnelCounts get() = core.tally.counts()

    private val ends =
        object : DatagramRingReader.Ends {
            override suspend fun closed(): DatagramReceipt.Closed = DatagramReceipt.Closed(core.awaitEnd())
        }

    /** Sends [payload] to the target through the proxy. [options] change nothing: see [capabilities]. */
    override fun send(
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = core.send(payload)

    @InternalIoApi
    public override val inARow: InlineRun = InlineRun()

    @InternalIoApi
    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        // A datagram already queued is lent without suspending, so without making a continuation.
        if (reader.pollOne(handler)) return ReceiveStep.Delivered
        return reader.awaitOne(ends, handler)
    }

    /**
     * Waits until the tunnel carries a payload of [payload], or is over. A connection begins with the 1,200 octets every path carries and then
     * finds out what its own does, a second or two after it was opened: until then a tunnel carries about 1,150, too few for QUIC, whose
     * first packets have 1,200. On a path that carries no more this never returns: bound it with `withTimeout`.
     */
    public suspend fun awaitRoomFor(payload: ByteCount): UdpTunnelRoom = core.awaitRoomFor(payload, clock)

    /**
     * Suspends until the tunnel is over, and answers why: [End.PeerFinished] when the proxy closed its socket, [End.PeerReset] when it lost the
     * way to the target, [End.WeClosed] after [close], [End.WeFinished] when the connection was closed gracefully.
     */
    public suspend fun awaitEnd(): End = core.awaitEnd()

    /** Closes the tunnel: the proxy closes its socket. Datagrams received and not read are dropped. */
    override fun close(): Unit = core.settle(TunnelOver.Closed)

    override fun toString(): String = "UdpTunnel($target)"

    internal companion object {
        val CAPABILITIES = DatagramCapabilities { present(DatagramCapability.DontFragment) }
    }
}

/** What [UdpTunnel.awaitRoomFor] waited for. */
@ExperimentalHttpApi
public sealed interface UdpTunnelRoom {
    /** The tunnel carries a payload of that size now. */
    public data object Enough : UdpTunnelRoom

    /** The tunnel is over, for [end]. */
    @Value
    public class Ended(
        public val end: End,
    ) : UdpTunnelRoom
}

/** What became of a tunnel's datagrams until now, as the end that counts them saw it. */
@ExperimentalHttpApi
@Value
public class UdpTunnelCounts internal constructor(
    /** Sent into the tunnel. */
    public val sent: Long,
    /** Not sent: the connection's send queue was full, or a proxy's rate was used up. */
    public val sendsDropped: Long,
    /** Not sent: larger than a datagram of the connection could be. */
    public val sendsTooBig: Long,
    /** Received out of the tunnel and handed on: to the app, or by a proxy to the target. */
    public val received: Long,
    /** Received and dropped: nobody read in time, the proxy's rate was used up, or the way to the target did not take it. */
    public val receivesDropped: Long,
    /** Received with a Context ID nobody registered, and dropped (RFC 9298 section 5). */
    public val unknownContext: Long,
)

/** The client's side of what comes out of a tunnel to [target]: a bounded ring, read by the app. */
internal class TunnelInbox(
    target: Dial.HostPort,
    bound: DatagramQueueBound,
    factory: BufferFactory,
) : PayloadSink {
    val peer: SocketAddress = SocketAddress(target.host.standInAddress(), target.port)
    val ring = SessionDatagramRing(bound, factory)

    override fun take(payload: ReadBuffer): PayloadTaken = ring.takes(payload, peer)

    override fun over() = ring.close()
}

/** Queues [payload], [from] that peer, for the app. */
internal fun SessionDatagramRing.takes(
    payload: ReadBuffer,
    from: SocketAddress,
): PayloadTaken {
    val before = dropped
    return when (offer(payload, from)) {
        // Queued, in the place of the oldest when the ring was full: one of the two is lost.
        RingOffer.Queued -> if (dropped == before) PayloadTaken.Taken else PayloadTaken.Dropped
        RingOffer.DroppedNewest, RingOffer.Closed -> PayloadTaken.Dropped
    }
}

/** The address a literal is; for a name, one that stands for it. */
private fun Host.standInAddress(): IpAddress =
    when (this) {
        is Host.Literal -> address
        is Host.Name -> DISCARD_ONLY
    }

/** `100::1`, of the discard-only prefix (RFC 6666). */
private val DISCARD_ONLY = IpAddress.V6(0x0100_0000_0000_0000L, 1L)
