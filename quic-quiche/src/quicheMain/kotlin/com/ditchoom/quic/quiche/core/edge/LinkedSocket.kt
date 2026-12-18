package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.loop.LoopIo
import com.ditchoom.quic.quiche.core.ready.ClientIo
import com.ditchoom.quic.quiche.core.ready.clientIoOfThisProcess
import com.ditchoom.quic.quiche.core.udp.GrantedBuffers
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.Thrown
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

/** The links this platform's native stack can open: Kotlin/Native Linux's epoll engine; no other native stack has one. */
internal expect fun nativeLinks(): NativeLinks

/** A client's socket on the native stack that is a link of the platform's engine, which the loop's poller watches by its descriptor. */
@OptIn(InternalDatagramLoopApi::class)
internal class LinkedSocket(
    val opened: Opened.Link,
    val links: NativeLinks.Engine,
    /** The peer every socket of this connection is connected to, as a second socket's spec names it. */
    val peer: PathKey,
    val buffers: SocketBuffers,
    /** The sockets are unconnected, naming [peer] on each send and dropping what arrives from any other address. */
    val clients: ClientSockets,
)

/**
 * Opens the first socket of a client on the native stack as a link of the platform's engine, when the process runs its
 * clients over links and the platform has an engine. Nothing is opened, and nothing falls back, when it does not: the
 * answer says so and the caller opens the core's own socket.
 */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
internal fun openLinkedSocket(
    io: LoopIo.Native,
    bind: PathKey,
    peer: SocketPeer,
    buffers: SocketBuffers,
    pin: FirstPin,
): LinkedOpen {
    if (clientIoOfThisProcess() != ClientIo.Link || peer !is SocketPeer.Connected || pin !is FirstPin.Default) return LinkedOpen.NotLinked
    val links =
        when (val available = nativeLinks()) {
            is NativeLinks.Absent -> return LinkedOpen.NotLinked
            is NativeLinks.Engine -> available
        }
    val spec = specOf(bind, peer.peer, buffers, links.clients)
    return when (val opened = links.engine.open(spec)) {
        is Opened.Refused -> raise(Raised.Thrown(LinkSocketRefused(opened.refusal)), QuicCloseCircumstance.HandshakeFailed)
        is Opened.Link -> {
            val granted = opened.granted
            val (receive, send) =
                when (granted) {
                    is GrantedSocketBuffers.Granted -> granted.receive.toInt() to granted.send.toInt()
                    is GrantedSocketBuffers.NotReported -> buffers.receiveBytes to buffers.sendBytes
                }
            LinkedOpen.Linked(
                StackSocket.Linked(
                    LinkedSocket(opened, links, peer.peer, buffers, links.clients),
                    io,
                    SocketBound(sourceOf(links, opened, bind, peer.peer, buffers), GrantedBuffers(buffers, receive, send)),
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
    peer: PathKey,
    buffers: SocketBuffers,
): PathKey {
    val local = opened.local.toPathKey()
    if (links.clients != ClientSockets.UnconnectedNamingPeer || local.hi != 0L || local.lo != 0L) return local
    val routed = links.engine.open(specOf(PathKey(bind.family, 0, bind.hi, bind.lo), peer, buffers, ClientSockets.ConnectedToPeer))
    if (routed !is Opened.Link) return local
    val source = routed.local.toPathKey()
    routed.link.close()
    return PathKey(source.family, local.port, source.hi, source.lo)
}

private fun ByteCount.toInt(): Int = inWholeBytes.toInt()

/** What opening a client's first socket as a link came to. */
internal sealed interface LinkedOpen {
    data object NotLinked : LinkedOpen

    class Linked(
        val socket: StackSocket.Linked,
    ) : LinkedOpen
}

/** The spec of a client's socket at [bind], connected to [peer]: one datagram per call, never fragmented, on the default route. */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
internal fun specOf(
    bind: PathKey,
    peer: PathKey,
    buffers: SocketBuffers,
    clients: ClientSockets,
): LinkSpec =
    LinkSpec(
        local = bind.toPeerKey(),
        peering = if (clients == ClientSockets.UnconnectedNamingPeer) Peering.Unconnected else Peering.Connected(peer.toPeerKey()),
        binding = NetworkBinding.DefaultRoute,
        share = PortShare.Alone,
        buffers = SocketBufferSizes.Sized(send = buffers.sendBytes.bytes, receive = buffers.receiveBytes.bytes),
        batching = UdpBatching.Newest,
        fragmentation = Fragmentation.Never,
    )

/** The io of a linked socket: a second socket is a link of the same engine, on a port of its own, connected to the same peer. */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
internal fun LinkedSocket.io(slab: ReceiveSlab): LinkBatchIo =
    LinkBatchIo(
        opened,
        { _, bind, pin ->
            when (pin) {
                // A radio's network is the platform's to pin; the epoll engine opens on the default route only.
                is SocketPin.Network -> BesideLink.Unpinnable
                is SocketPin.Default ->
                    when (val made = links.engine.open(specOf(bind, peer, buffers, clients))) {
                        is Opened.Link -> BesideLink.Made(made, sourceOf(links, made, bind, peer, buffers))
                        is Opened.Refused -> BesideLink.Refused(Thrown(LinkSocketRefused(made.refusal)))
                    }
            }
        },
        links.probe,
        slab,
        unconnectedTo = if (clients == ClientSockets.UnconnectedNamingPeer) peer else null,
    )
