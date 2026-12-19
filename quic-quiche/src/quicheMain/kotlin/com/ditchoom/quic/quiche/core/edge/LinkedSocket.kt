package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.NativeSocketRefusal
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.quic.quiche.core.loop.LoopIo
import com.ditchoom.quic.quiche.core.ready.IoLane
import com.ditchoom.quic.quiche.core.udp.GrantedBuffers
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.isWildcard
import com.ditchoom.quic.quiche.link.BesideLink
import com.ditchoom.quic.quiche.link.LinkBatchIo
import com.ditchoom.quic.quiche.link.ReceiveSlab
import com.ditchoom.quic.quiche.link.toPathKey
import com.ditchoom.quic.quiche.link.toPeerKey
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.Fragmentation
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opened
import com.ditchoom.udp.Peering
import com.ditchoom.udp.PortShare
import com.ditchoom.udp.SocketBufferSizes
import com.ditchoom.udp.UdpBatching

/** How a client's sockets are set up: connected to the peer, or unconnected and naming it on each send. */
internal enum class ClientSockets { ConnectedToPeer, UnconnectedNamingPeer }

/** What a platform's native stack opens links with: an engine, or nothing. */
@OptIn(InternalDatagramLoopApi::class)
internal sealed interface NativeLinks {
    data object Absent : NativeLinks

    /** [engine] opens the links, and [probe] says whether the socket under one is still open. */
    class Engine(
        val engine: DatagramEngine,
        val probe: (DatagramLink) -> SocketProbe,
        /** What the loop's poller watches: read each time the socket is added or removed, so a socket that changed under it is the one watched. */
        val watch: (() -> LinkWaits) -> SocketRef,
        /**
         * Whether a client's sockets are opened unconnected and name the peer on each batch. Only where a connected socket's batch send can
         * wait for kernel memory (macOS: `sendmsg_x` on a connected datagram socket sleeps, an unconnected one takes the per-message path
         * that returns ENOBUFS instead).
         */
        val clients: ClientSockets = ClientSockets.ConnectedToPeer,
    ) : NativeLinks
}

/** The links this platform's native stack can open: Kotlin/Native Linux's epoll engine, and Apple's Network.framework and POSIX engine. */
internal expect fun nativeLinks(): NativeLinks

/** A client's, or a server's, socket on the native stack that is a link of the platform's engine, which the loop's poller watches by its descriptor. */
@OptIn(InternalDatagramLoopApi::class)
internal class LinkedSocket(
    val opened: Opened.Link,
    val links: NativeLinks.Engine,
    /** The peer every socket of this connection is connected to, as a second socket's spec names it; none for a server's any-peer socket. */
    val peer: SocketPeer,
    val buffers: SocketBuffers,
    /** The sockets are unconnected, naming [peer] on each send and dropping what arrives from any other address. */
    val clients: ClientSockets,
)

/**
 * Opens the first socket of a client, or a server's one socket, on the native stack as a link of the platform's engine, when
 * [lane] is [IoLane.Link] and the platform has an engine. Nothing is opened, and nothing falls back, when it does not: the
 * answer says so and the caller opens the core's own socket.
 */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
internal fun openLinkedSocket(
    io: LoopIo.Native,
    bind: PathKey,
    peer: SocketPeer,
    buffers: SocketBuffers,
    pin: FirstPin,
    lane: IoLane,
): LinkedOpen {
    if (lane != IoLane.Link || pin !is FirstPin.Default) return LinkedOpen.NotLinked
    val links =
        when (val available = nativeLinks()) {
            is NativeLinks.Absent -> return LinkedOpen.NotLinked
            is NativeLinks.Engine -> available
        }
    val spec = specOf(bind, peer, buffers, links.clients)
    return when (val opened = links.engine.open(spec)) {
        is Opened.Refused -> raise(openRefusedAs(opened.refusal), QuicCloseCircumstance.HandshakeFailed)
        is Opened.Link -> {
            val granted = opened.granted
            val (receive, send) =
                when (granted) {
                    is GrantedSocketBuffers.Granted -> granted.receive.toInt() to granted.send.toInt()
                    is GrantedSocketBuffers.NotReported -> buffers.receiveBytes to buffers.sendBytes
                }
            LinkedOpen.Linked(
                StackSocket.Linked(
                    LinkedSocket(opened, links, peer, buffers, links.clients),
                    io,
                    SocketBound(sourceOf(links, opened, bind, peer, buffers), GrantedBuffers(buffers, receive, send)),
                ),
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
    links: NativeLinks.Engine,
    opened: Opened.Link,
    bind: PathKey,
    peer: SocketPeer,
    buffers: SocketBuffers,
): PathKey {
    val local = opened.local.toPathKey()
    // A server's socket is bound where it was asked to be: no route picks its address.
    if (peer !is SocketPeer.Connected) return local
    if (links.clients != ClientSockets.UnconnectedNamingPeer || local.hi != 0L || local.lo != 0L) return local
    val routed = links.engine.open(specOf(PathKey(bind.family, 0, bind.hi, bind.lo), peer, buffers, ClientSockets.ConnectedToPeer))
    if (routed !is Opened.Link) return local
    val source = routed.local.toPathKey()
    routed.link.close()
    return PathKey(source.family, local.port, source.hi, source.lo)
}

/**
 * What a socket the engine refused to open fails as: a port in use or a full descriptor table fail as they do for a socket the core opens
 * (qnet's refusal, which a bind reports as it always has), any other refusal as the engine's own.
 */
private fun openRefusedAs(refusal: DatagramRefusal): Raised {
    if (refusal is DatagramRefusal.Address.InUse) return Raised.SocketRefused(NativeSocketRefusal(SocketRefusal.EAddrInUse))
    if (refusal is DatagramRefusal.Descriptors.Process) return Raised.SocketRefused(NativeSocketRefusal(SocketRefusal.EMFile))
    if (refusal is DatagramRefusal.Descriptors.System) return Raised.SocketRefused(NativeSocketRefusal(SocketRefusal.ENFile))
    return Raised.Thrown(LinkSocketRefused(refusal))
}

private fun ByteCount.toInt(): Int = inWholeBytes.toInt()

/** What opening a client's first socket as a link came to. */
internal sealed interface LinkedOpen {
    data object NotLinked : LinkedOpen

    class Linked(
        val socket: StackSocket.Linked,
    ) : LinkedOpen
}

/**
 * The spec of a socket at [bind] for [peer]: connected to it, or unconnected where a client names the peer on each send or a server
 * hears every peer. One datagram per call, never fragmented, on the default route. A wildcard at port 0 is the engine's own wildcard
 * (no family named), which it opens dual-stack and, on Darwin, takes its port from the IPv4 table as the direct path does.
 */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
internal fun specOf(
    bind: PathKey,
    peer: SocketPeer,
    buffers: SocketBuffers,
    clients: ClientSockets,
): LinkSpec =
    LinkSpec(
        local =
            if (peer is SocketPeer.Unconnected &&
                bind.isWildcard() &&
                bind.port == 0
            ) {
                PeerKey.Unknown
            } else {
                bindKeyOf(bind, peer).toPeerKey()
            },
        peering =
            when (peer) {
                is SocketPeer.Unconnected -> Peering.Unconnected
                is SocketPeer.Connected ->
                    if (clients == ClientSockets.UnconnectedNamingPeer) Peering.Unconnected else Peering.Connected(peer.peer.toPeerKey())
            },
        binding = NetworkBinding.DefaultRoute,
        share = PortShare.Alone,
        buffers = SocketBufferSizes.Sized(send = buffers.sendBytes.bytes, receive = buffers.receiveBytes.bytes),
        batching = UdpBatching.Newest,
        fragmentation = Fragmentation.Never,
    )

/** The io of a linked socket: a second socket is a link of the same engine, on a port of its own, connected to the same peer. */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
internal fun LinkedSocket.io(
    slab: ReceiveSlab,
    wake: () -> Unit,
): LinkBatchIo =
    LinkBatchIo(
        opened,
        { _, bind, pin ->
            when (pin) {
                // A radio's network is the platform's to pin; the epoll engine opens on the default route only.
                is SocketPin.Network -> BesideLink.Unpinnable
                is SocketPin.Default ->
                    when (peer) {
                        // Only a client moves: a server's socket has no second one.
                        is SocketPeer.Unconnected -> BesideLink.Unsupported
                        is SocketPeer.Connected ->
                            when (val made = links.engine.open(specOf(bind, peer, buffers, clients))) {
                                is Opened.Link -> BesideLink.Made(made, sourceOf(links, made, bind, peer, buffers))
                                is Opened.Refused -> BesideLink.Refused(Thrown(LinkSocketRefused(made.refusal)))
                            }
                    }
            }
        },
        links.probe,
        slab,
        wake = wake,
        unconnectedTo =
            when (peer) {
                is SocketPeer.Connected -> if (clients == ClientSockets.UnconnectedNamingPeer) peer.peer else null
                is SocketPeer.Unconnected -> null
            },
    )
