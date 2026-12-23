package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.NativeSocketRefusal
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.quic.quiche.core.loop.LoopIo
import com.ditchoom.quic.quiche.core.udp.GrantedBuffers
import com.ditchoom.quic.quiche.core.udp.PinBinding
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.binding
import com.ditchoom.quic.quiche.isWildcard
import com.ditchoom.quic.quiche.link.BesideLink
import com.ditchoom.quic.quiche.link.ClientSockets
import com.ditchoom.quic.quiche.link.LinkBatchIo
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.link.ReceiveKeys
import com.ditchoom.quic.quiche.link.ReceiveSlab
import com.ditchoom.quic.quiche.link.toPathKey
import com.ditchoom.quic.quiche.link.toPeerKey
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkBind
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opened
import com.ditchoom.udp.Peering
import com.ditchoom.udp.SocketBufferSizes
import com.ditchoom.udp.WildcardStack

/** A client's, or a server's, socket on the native stack that is a link of the platform's engine, which the loop's poller watches by its descriptor. */
@OptIn(InternalDatagramLoopApi::class)
internal class LinkedSocket(
    val opened: Opened.Link,
    val links: NativeLinks,
    /** The peer every socket of this connection is connected to, as a second socket's spec names it; none for a server's any-peer socket. */
    val peer: SocketPeer,
    val buffers: SocketBuffers,
    /** What the connection's options allow its sockets to batch. */
    val batching: UdpBatching,
    /** The sockets are unconnected, naming [peer] on each send and dropping what arrives from any other address. */
    val clients: ClientSockets,
)

/**
 * Opens the first socket of a client, or a server's one socket, as a link of the loop's stack engine, pinned to [pin]'s network when
 * it is a radio's. An engine that refuses, or cannot pin, fails the connect or the serve typed; nothing falls back to another kind of socket.
 */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
internal fun openLinkedSocket(
    io: LoopIo,
    bind: PathKey,
    peer: SocketPeer,
    buffers: SocketBuffers,
    batching: UdpBatching,
    pin: FirstPin,
): StackSocket.Linked {
    val links = io.links()
    val spec = specOf(bind, peer, buffers, links.clients, pin.binding(), batching)
    return when (val opened = links.engine.open(spec)) {
        is Opened.Refused -> raise(pin.openRefusedAs(opened.refusal), QuicCloseCircumstance.HandshakeFailed)
        is Opened.Link -> {
            val granted = opened.granted
            val (receive, send) =
                when (granted) {
                    is GrantedSocketBuffers.Granted -> granted.receive.toInt() to granted.send.toInt()
                    is GrantedSocketBuffers.NotReported -> buffers.receiveBytes to buffers.sendBytes
                }
            StackSocket.Linked(
                LinkedSocket(opened, links, peer, buffers, batching, links.clients),
                SocketBound(sourceOf(links, opened, bind, peer, buffers, batching, spec.binding), GrantedBuffers(buffers, receive, send)),
            )
        }
    }
}

/**
 * The address the connection's packets leave from, as the core and quiche name this path. A connected socket's kernel has picked it. An
 * unconnected socket bound to the wildcard has not, so the route's choice is asked of a connected socket opened and closed for it, and the
 * answer is the port the socket holds with that address.
 */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
private fun sourceOf(
    links: NativeLinks,
    opened: Opened.Link,
    bind: PathKey,
    peer: SocketPeer,
    buffers: SocketBuffers,
    batching: UdpBatching,
    binding: NetworkBinding,
): PathKey {
    val local = opened.local.toPathKey()
    // A server's socket is bound where it was asked to be: no route picks its address.
    if (peer !is SocketPeer.Connected) return local
    if (links.clients != ClientSockets.UnconnectedNamingPeer || local.hi != 0L || local.lo != 0L) return local
    val routed =
        links.engine.open(
            specOf(PathKey(bind.family, 0, bind.hi, bind.lo), peer, buffers, ClientSockets.ConnectedToPeer, binding, batching),
        )
    if (routed !is Opened.Link) return local
    val source = routed.local.toPathKey()
    routed.link.close()
    return PathKey(source.family, local.port, source.hi, source.lo)
}

/**
 * What a socket the engine refused to open fails as: a port in use or a full descriptor table fail as they always have (qnet's refusal, which a bind
 * reports as it always has); under a pin, a pin the platform refused, or no route to the peer from the radio's network (its address family, say),
 * is the radio offering no path; any other refusal is the engine's own.
 */
internal fun FirstPin.openRefusedAs(refusal: DatagramRefusal): Raised {
    if (refusal is DatagramRefusal.Address.InUse) return Raised.SocketRefused(NativeSocketRefusal(SocketRefusal.EAddrInUse))
    if (refusal is DatagramRefusal.Descriptors.Process) return Raised.SocketRefused(NativeSocketRefusal(SocketRefusal.EMFile))
    if (refusal is DatagramRefusal.Descriptors.System) return Raised.SocketRefused(NativeSocketRefusal(SocketRefusal.ENFile))
    val offersNoPath =
        this is FirstPin.Radio &&
            (
                refusal is DatagramRefusal.Pin ||
                    refusal == DatagramRefusal.LinkRefusal.NetworkGone ||
                    refusal is DatagramRefusal.PeerRefusal.Unreachable.NoRoute
            )
    return if (offersNoPath) noPath(LinkSocketRefused(refusal)) else Raised.Thrown(LinkSocketRefused(refusal))
}

private fun ByteCount.toInt(): Int = inWholeBytes.toInt()

/**
 * The spec of a socket at [bind] for [peer]: connected to it, or unconnected where a client names the peer on each send or a server
 * hears every peer. One datagram per call, never fragmented, on the default route.
 */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
internal fun specOf(
    bind: PathKey,
    peer: SocketPeer,
    buffers: SocketBuffers,
    clients: ClientSockets,
    binding: NetworkBinding = NetworkBinding.DefaultRoute,
    batching: UdpBatching = UdpBatching.Newest,
): LinkSpec =
    LinkSpec
        .of(linkBindOf(bindKeyOf(bind, peer)))
        .withPeering(
            peering =
                when (peer) {
                    is SocketPeer.Unconnected -> Peering.AnyPeer
                    is SocketPeer.Connected ->
                        if (clients == ClientSockets.UnconnectedNamingPeer) Peering.AnyPeer else Peering.OnePeer(peer.peer.toPeerKey())
                },
        ).withBinding(binding)
        .withBuffers(SocketBufferSizes.Sized(send = buffers.sendBytes.bytes, receive = buffers.receiveBytes.bytes))
        .withBatching(batching.toEngine())
        .withFragmentation(Fragmentation.Forbidden)

/** The bind of [key]: an IPv6 wildcard takes IPv4 too, as every QUIC socket on one always has. */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
private fun linkBindOf(key: PathKey): LinkBind =
    when {
        !key.isWildcard() -> LinkBind.At(key.toPeerKey())
        key.family == 6 -> LinkBind.Wildcard.of(WildcardStack.Dual).withPort(key.port)
        else -> LinkBind.Wildcard.of(WildcardStack.V4).withPort(key.port)
    }

/** The engine's name for a batching the connection's options allow. */
private fun UdpBatching.toEngine(): com.ditchoom.udp.UdpBatching =
    when (this) {
        UdpBatching.Newest -> com.ditchoom.udp.UdpBatching.Newest
        UdpBatching.PublicCallsOnly -> com.ditchoom.udp.UdpBatching.PublicCallsOnly
        UdpBatching.WithoutSegments -> com.ditchoom.udp.UdpBatching.WithoutSegments
        UdpBatching.OneDatagramPerCall -> com.ditchoom.udp.UdpBatching.OneDatagramPerCall
    }

/**
 * A second socket beside [this] one's carrying socket: a link of the same engine, bound to [bind]'s address on a port of its own, connected
 * to the same peer and on [binding]'s network. Only a client moves: a server's one socket has none.
 */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
private fun LinkedSocket.besideOn(
    bind: PathKey,
    binding: NetworkBinding,
): BesideLink =
    when (peer) {
        is SocketPeer.Unconnected -> BesideLink.Unsupported
        is SocketPeer.Connected ->
            when (val made = links.engine.open(specOf(bind, peer, buffers, clients, binding, batching))) {
                is Opened.Link -> BesideLink.Made(made, sourceOf(links, made, bind, peer, buffers, batching, binding))
                is Opened.Refused ->
                    if (made.refusal is DatagramRefusal.Pin.Unpinnable) {
                        BesideLink.Unpinnable
                    } else {
                        BesideLink.Refused(Thrown(LinkSocketRefused(made.refusal)))
                    }
            }
    }

/**
 * An unconnected socket bound to the IPv4 wildcard listens on both families, as the JDK's channel does: it is opened as
 * an IPv6 wildcard socket that also takes IPv4.
 */
internal fun bindKeyOf(
    bind: PathKey,
    peer: SocketPeer,
): PathKey =
    when (peer) {
        is SocketPeer.Unconnected -> if (bind.isWildcard()) PathKey(6, bind.port, 0L, 0L) else bind
        is SocketPeer.Connected -> bind
    }

/** The io of a linked socket: a second socket is a link of the same engine, on a port of its own, connected to the same peer. */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
internal fun LinkedSocket.io(
    slab: ReceiveSlab,
    ledger: LinkLedger,
    wake: () -> Unit,
): LinkBatchIo =
    LinkBatchIo(
        opened,
        { _, bind, pin ->
            when (pin) {
                is SocketPin.Network ->
                    when (val binding = pin.handle.binding()) {
                        is PinBinding.Unpinnable -> BesideLink.Unpinnable
                        is PinBinding.Binds -> besideOn(bind, binding.binding)
                    }
                is SocketPin.Default -> besideOn(bind, NetworkBinding.DefaultRoute)
            }
        },
        links.probe,
        slab,
        wake = wake,
        ledger = ledger,
        senders =
            when (peer) {
                is SocketPeer.Connected -> ReceiveKeys.ONE
                is SocketPeer.Unconnected -> ReceiveKeys.MANY
            },
        unconnectedTo =
            when (peer) {
                is SocketPeer.Connected -> if (clients == ClientSockets.UnconnectedNamingPeer) peer.peer else null
                is SocketPeer.Unconnected -> null
            },
    )
