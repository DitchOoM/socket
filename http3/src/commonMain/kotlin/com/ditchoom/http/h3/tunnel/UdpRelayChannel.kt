@file:OptIn(
    ExperimentalDatagramApi::class,
    InternalIoApi::class,
    InternalSocketApi::class,
    ExperimentalSansIoApi::class,
    ExperimentalAtomicApi::class,
    EngineApi::class,
)

package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h3.CapsuleTaken
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.webtransport.DatagramRingReader
import com.ditchoom.http.h3.webtransport.SessionDatagramRing
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.udp.AnyPeerDatagramChannel
import com.ditchoom.udp.DatagramCapabilities
import com.ditchoom.udp.DatagramSendOptions
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A public UDP address at a proxy, held over an HTTP/3 connection (draft-ietf-masque-connect-udp-listen-16), as a bound UDP socket: whatever
 * anybody sends to [localAddress] is received here with its sender's own address, and what is sent here leaves from [localAddress]. This end
 * needs no address of its own that others can reach. A server of any UDP protocol runs over it unchanged, QUIC among them
 * (`bindQuic(engine, channel, …)`).
 *
 * A proxy of this library sends only to somebody who wrote first, and drops the rest without a word, as a router does. So this end answers;
 * it does not call. Two such addresses do not reach each other: one end dials the other's with a socket of its own.
 *
 * Datagrams may be lost and reordered as UDP's are. A sender's address is what the proxy saw, so it can be forged as any UDP sender's.
 * It ends with [close], with its connection, or when the proxy ends it: [awaitEnd] says which.
 */
@ExperimentalHttpApi
public class UdpRelayChannel internal constructor(
    private val core: TunnelCore,
    private val inbox: RelayInbox,
    /** Where others reach this end, at the proxy: the address to tell them. */
    override val localAddress: SocketAddress,
    /** More addresses of the same kind, when the proxy gave more than one: for the other IP family, as a rule. */
    public val otherAddresses: List<SocketAddress>,
    private val clock: Clock,
) : AnyPeerDatagramChannel {
    private val reader = DatagramRingReader(inbox.ring)

    private val ends =
        object : DatagramRingReader.Ends {
            override suspend fun closed(): DatagramReceipt.Closed = DatagramReceipt.Closed(core.awaitEnd())
        }

    /** Only that a datagram is never fragmented: no other option reaches the packets that leave the proxy. */
    override val capabilities: DatagramCapabilities get() = UdpTunnel.CAPABILITIES

    override val delivery: DatagramDelivery get() = DatagramDelivery.Raw

    /** The largest UDP payload that can go to any peer now; it grows when the connection finds that its path carries more ([awaitRoomFor]). */
    override val maxPayload: ByteCount get() = core.maxPayload

    override val isOpen: Boolean get() = core.isOpen

    /** The datagrams so far, of all peers together. */
    public val counts: UdpTunnelCounts get() = core.tally.counts()

    /** Sends [payload] to [to] from the proxy's address. [options] change nothing: see [capabilities]. */
    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = inbox.send(core, to, payload)

    @InternalIoApi
    public override val inARow: InlineRun = InlineRun()

    @InternalIoApi
    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        // A datagram already queued is lent without suspending, so without making a continuation.
        if (reader.pollOne(handler)) return ReceiveStep.Delivered
        return reader.awaitOne(ends, handler)
    }

    /**
     * Waits until a datagram to any peer may carry [payload], or the relay is over: QUIC, whose first packets have 1,200 octets, needs that
     * much. As [UdpTunnel.awaitRoomFor]; on a path that carries no more it never returns, so bound it with `withTimeout`.
     */
    public suspend fun awaitRoomFor(payload: ByteCount): UdpTunnelRoom = core.awaitRoomFor(payload, clock)

    /** Suspends until the relay is over, and answers why, in the words of [UdpTunnel.awaitEnd]. */
    public suspend fun awaitEnd(): End = core.awaitEnd()

    /** Gives the address back: the proxy closes its socket. Datagrams received and not read are dropped. */
    override fun close(): Unit = core.settle(TunnelOver.Closed)

    override fun toString(): String = "UdpRelayChannel($localAddress)"
}

/** The client's side of what comes out of a relay: a bounded ring for all senders, and the peers met lately, so that naming one costs nothing. */
internal class RelayInbox(
    private val quarterId: Long,
    bound: DatagramQueueBound,
    factory: BufferFactory,
) : RelayForm<RelayPeer>(RelayContexts(H3Role.Client, quarterId, MOST_PEERS)) {
    val ring = SessionDatagramRing(bound, factory, tally)

    /** The last [MOST_PEERS] met, the newest last: a cache and no limit, for one that fell out is met again. */
    private val met = AtomicReference<List<RelayPeer>>(emptyList())

    /** The proxy is asked to let in whoever writes: the first thing said, once it granted the relay. */
    fun begin() = contexts.openForAnyone().let { }

    fun send(
        core: TunnelCore,
        to: SocketAddress,
        payload: ReadBuffer,
    ): DatagramSend {
        val peer = peerAt(to)
        // One that wrote is one the proxy knows: a context of its own saves its address in every datagram.
        if (peer.hasWritten && peer.takeOffer() && contexts.offer(peer) === Heard.Unread) core.settle(unread(contexts))
        return contexts.wayTo(peer, { core.send(payload, it) }, { DatagramSend.Dropped.Full })
    }

    private fun peerAt(address: SocketAddress): RelayPeer {
        val known = met.load()
        for (i in known.indices) if (known[i].address == address) return known[i]
        return meetNew(address)
    }

    /** The peer at [address], met for the first time, or again. */
    private fun meetNew(address: SocketAddress): RelayPeer {
        val key = RelayPeer.keyOf(address)
        val new = RelayPeer(address, quarterId)
        while (true) {
            val seen = met.load()
            seen.firstOrNull { it.key == key }?.let { return it }
            if (met.compareAndSet(seen, (seen + new).takeLast(MOST_PEERS))) return new
        }
    }

    override fun meet(address: SocketAddress): Met<RelayPeer> = Met.Known(peerAt(address))

    override fun named(
        hi: Long,
        lo: Long,
        port: Int,
        datagram: ReadBuffer,
        at: Int,
    ): DatagramTaken {
        val known = met.load()
        for (i in known.indices) if (known[i].isAt(hi, lo, port)) return payload(known[i], datagram)
        return payload(meetNew(AddressForm.standingAt(datagram, at)), datagram)
    }

    override fun payload(
        peer: RelayPeer,
        payload: ReadBuffer,
    ): DatagramTaken {
        peer.wrote()
        return ring.takes(payload, peer.address)
    }

    /** The proxy lets nobody new in: without that there is no relay, so it is over, as if the proxy had finished it. */
    override fun anyoneClosed(): CapsuleTaken<TunnelOver> = CapsuleTaken.Answer(TunnelOver.PeerFinished)

    override fun over() = ring.close()

    private companion object {
        /** The peers remembered, and the contexts for one peer each that are open at once. */
        const val MOST_PEERS = 64
    }
}
