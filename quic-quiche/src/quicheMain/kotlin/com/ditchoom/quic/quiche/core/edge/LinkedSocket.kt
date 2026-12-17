package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.PollHandle
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.socketRefOf
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.ready.ClientIo
import com.ditchoom.quic.quiche.core.ready.clientIoOfThisProcess
import com.ditchoom.quic.quiche.core.udp.BesideLink
import com.ditchoom.quic.quiche.core.udp.BesideLinks
import com.ditchoom.quic.quiche.core.udp.GrantedBuffers
import com.ditchoom.quic.quiche.core.udp.LinkBatchIo
import com.ditchoom.quic.quiche.core.udp.LinkProbe
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.toPathKey
import com.ditchoom.quic.quiche.core.udp.toPeerKey
import com.ditchoom.quic.quiche.core.loop.LoopIo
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

/** What a platform's native stack opens links with: an engine, or nothing. */
@OptIn(InternalDatagramLoopApi::class)
internal sealed interface NativeLinks {
    data object Absent : NativeLinks

    /** [engine] opens the links, and [probe] says whether the socket under one is still open. */
    class Engine(
        val engine: DatagramEngine,
        val probe: LinkProbe,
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
    val spec = specOf(bind, peer.peer, buffers)
    return when (val opened = links.engine.open(spec)) {
        is Opened.Refused -> raise(Raised.Thrown(IllegalStateException("the client's socket was refused: ${opened.refusal}")), QuicCloseCircumstance.HandshakeFailed)
        is Opened.Link -> {
            val granted = opened.granted
            val (receive, send) =
                when (granted) {
                    is GrantedSocketBuffers.Granted -> granted.receive.toInt() to granted.send.toInt()
                    is GrantedSocketBuffers.NotReported -> buffers.receiveBytes to buffers.sendBytes
                }
            LinkedOpen.Linked(
                StackSocket.Linked(
                    LinkedSocket(opened, links, peer.peer, buffers),
                    io,
                    SocketBound(opened.local.toPathKey(), GrantedBuffers(buffers, receive, send)),
                ),
            )
        }
    }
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
): LinkSpec =
    LinkSpec(
        local = bind.toPeerKey(),
        peering = Peering.Connected(peer.toPeerKey()),
        binding = NetworkBinding.DefaultRoute,
        share = PortShare.Alone,
        buffers = SocketBufferSizes.Sized(send = ByteCount(buffers.sendBytes.toLong()), receive = ByteCount(buffers.receiveBytes.toLong())),
        batching = UdpBatching.Newest,
        fragmentation = Fragmentation.Never,
    )

/** The io of a linked socket: a second socket is a link of the same engine, on a port of its own, connected to the same peer. */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
internal fun LinkedSocket.io(): LinkBatchIo =
    LinkBatchIo(
        opened,
        BesideLinks { _, bind, pin ->
            when (pin) {
                // A radio's network is the platform's to pin; the epoll engine opens on the default route only.
                is SocketPin.Network -> BesideLink.Unpinnable
                is SocketPin.Default ->
                    when (val made = links.engine.open(specOf(bind, peer, buffers))) {
                        is Opened.Link -> BesideLink.Made(made, made.local.toPathKey())
                        is Opened.Refused -> BesideLink.Refused(Thrown(IllegalStateException("the second socket was refused: ${made.refusal}")))
                    }
            }
        },
        links.probe,
    )

/** The poller's reference to the descriptor under [waits]. */
@OptIn(InternalIoApi::class)
internal fun descriptorOf(waits: LinkWaits): SocketRef =
    when (waits) {
        is LinkWaits.Readiness -> socketRefOf { PollHandle.Descriptor(waits.fd) }
        else -> throw IllegalStateException("a linked socket on the native stack waits on its descriptor")
    }

@OptIn(InternalIoApi::class)
internal fun PeerKey.isUnknown(): Boolean = this == PeerKey.Unknown
