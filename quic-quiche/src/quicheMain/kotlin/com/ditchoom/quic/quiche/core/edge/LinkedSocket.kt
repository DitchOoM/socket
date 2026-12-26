package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.LinkSocketRefused
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.asNotOpened
import com.ditchoom.quic.quiche.core.life.ConnEnd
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
import com.ditchoom.quic.quiche.offersNoWay
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkBind
import com.ditchoom.udp.LinkInTheMaking
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opened
import com.ditchoom.udp.Opening
import com.ditchoom.udp.Peering
import com.ditchoom.udp.SocketBufferSizes
import com.ditchoom.udp.WildcardStack
import kotlinx.coroutines.channels.Channel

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
 * Opens the first socket of a client, connected to [peer], as a link of the loop's stack engine, pinned to [pin]'s network when it is a
 * radio's. An engine that refuses, or cannot pin, fails the connect typed; nothing falls back to another kind of socket. While the platform
 * takes its time making the socket (seconds, on Apple) this suspends: the setup lane it runs on is every connect's and every connection's
 * network news, and is held by no wait.
 */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
internal suspend fun openClientLink(
    io: LoopIo,
    bind: PathKey,
    peer: SocketPeer.Connected,
    buffers: SocketBuffers,
    batching: UdpBatching,
    pin: FirstPin,
): StackSocket.Linked {
    val links = io.links()
    val spec = specOf(bind, peer, buffers, links.clients, pin.binding(), batching)
    val opened =
        when (val opening = links.engine.openWithoutWaiting(spec)) {
            is Opening.Settled -> opening.opened
            is Opening.Arriving -> opening.making.made()
        }
    return linkedSocketOf(opened, links, bind, peer, buffers, batching, pin.binding(), pin::openRefusedAs)
}

/** Opens a server's one socket, which hears any peer, at [bind], as [openClientLink] does a client's: no platform takes its time over one. */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
internal fun openServerLink(
    io: LoopIo,
    bind: PathKey,
    buffers: SocketBuffers,
    batching: UdpBatching,
): StackSocket.Linked {
    val links = io.links()
    val peer = SocketPeer.Unconnected
    val opened = links.engine.open(specOf(bind, peer, buffers, links.clients, batching = batching))
    return linkedSocketOf(opened, links, bind, peer, buffers, batching, NetworkBinding.DefaultRoute, ::bindRefusedAs)
}

/** What became of a socket the platform takes its time making; one its caller gave up meanwhile is let go. */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class, InternalLinkLoopApi::class)
private suspend fun LinkInTheMaking.made(): Opened {
    val news = Channel<Unit>(Channel.CONFLATED)
    when (val by = waits) {
        is LinkWaits.Callbacks -> by.wake.install { news.trySend(Unit) }
        // Only a platform that calls back takes its time.
        is LinkWaits.Readiness, is LinkWaits.Channel, is LinkWaits.Completions -> Unit
    }
    var standing: Opening = Opening.Arriving(this)
    try {
        while (true) {
            // Asked once before the first wait: news that came before the wake was installed woke nobody.
            standing = settle()
            when (val now = standing) {
                is Opening.Settled -> return now.opened
                is Opening.Arriving -> news.receive()
            }
        }
    } finally {
        when (standing) {
            is Opening.Settled -> Unit
            is Opening.Arriving -> abandon()
        }
    }
}

/** The socket [opened] is, or the failure [refusedAs] names for its refusal. */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
private fun linkedSocketOf(
    opened: Opened,
    links: NativeLinks,
    bind: PathKey,
    peer: SocketPeer,
    buffers: SocketBuffers,
    batching: UdpBatching,
    binding: NetworkBinding,
    refusedAs: (DatagramRefusal.OpenRefusal) -> Raised.NotOpened,
): StackSocket.Linked =
    when (opened) {
        is Opened.Refused -> raise(refusedAs(opened.refusal), QuicCloseCircumstance.HandshakeFailed)
        is Opened.Link -> {
            val granted = opened.granted
            val (receive, send) =
                when (granted) {
                    is GrantedSocketBuffers.Granted -> granted.receive.toInt() to granted.send.toInt()
                    is GrantedSocketBuffers.NotReported -> buffers.receiveBytes to buffers.sendBytes
                }
            StackSocket.Linked(
                LinkedSocket(opened, links, peer, buffers, batching, links.clients),
                SocketBound(
                    opened.closedIfThrown { sourceOf(links, opened, bind, peer, buffers, batching, binding) },
                    GrantedBuffers(buffers, receive, send),
                ),
            )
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
    val asked =
        links.engine.openWithoutWaiting(
            specOf(bind.copy(port = 0), peer, buffers, ClientSockets.ConnectedToPeer, binding, batching),
        )
    val routed =
        when (asked) {
            is Opening.Settled -> asked.opened
            // This runs on a loop too. An engine that takes its time names the address itself, on the socket it opened.
            is Opening.Arriving -> return local.also { asked.making.abandon() }
        }
    if (routed !is Opened.Link) return local
    // The probe's link is closed whatever the answer: it is opened for nothing else.
    val source =
        try {
            routed.local.toPathKey()
        } finally {
            routed.link.close()
        }
    return source.copy(port = local.port)
}

/**
 * [answer], asked of the link [this] opened: the link is this caller's until a socket holds it, so one that [answer] fails on is closed
 * before the failure goes on.
 */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
private inline fun <T> Opened.Link.closedIfThrown(answer: () -> T): T {
    var held = false
    try {
        return answer().also { held = true }
    } finally {
        if (!held) link.close()
    }
}

/**
 * What a client's socket that the engine refused fails the connect as. No way to the peer from here is the connect's end [ConnEnd.NoUsablePath],
 * as it is when the route is asked first; under a pin that, or a pin the platform refused, is the radio offering no path; anything else is a
 * socket that could not be opened.
 */
internal fun FirstPin.openRefusedAs(refusal: DatagramRefusal.OpenRefusal): Raised.NotOpened =
    when (this) {
        is FirstPin.Default -> if (refusal.offersNoWay()) Raised.ConnEnded(ConnEnd.NoUsablePath) else bindRefusedAs(refusal)
        is FirstPin.Radio ->
            if (refusal.offersNoWay() || refusal is DatagramRefusal.Pin) noPath(LinkSocketRefused(refusal)) else bindRefusedAs(refusal)
    }

/** What a refused bind fails as. */
internal fun bindRefusedAs(refusal: DatagramRefusal.OpenRefusal): Raised.NotOpened = Raised.SocketRefused(refusal.asNotOpened())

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
        // The loop asks: a link that takes time to be ready must not hold up every connection on it.
        is SocketPeer.Connected ->
            besideOf(
                links.engine.openWithoutWaiting(specOf(bind, peer, buffers, clients, binding, batching)),
                bind,
                peer,
                binding,
            )
    }

/** A second link the platform is still making; once it settled, what [settled] makes of it. */
@OptIn(InternalDatagramLoopApi::class)
private class BesideInTheMaking(
    private val making: LinkInTheMaking,
    private val settled: (Opening) -> BesideLink,
) : BesideLink.Arriving {
    override val waits: LinkWaits get() = making.waits

    override fun settle(): BesideLink =
        when (val now = making.settle()) {
            is Opening.Arriving -> this
            is Opening.Settled -> settled(now)
        }

    override fun abandon() = making.abandon()
}

/** The second link as [opening] says it stands. */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
private fun LinkedSocket.besideOf(
    opening: Opening,
    bind: PathKey,
    peer: SocketPeer.Connected,
    binding: NetworkBinding,
): BesideLink =
    when (opening) {
        is Opening.Arriving -> BesideInTheMaking(opening.making) { besideOf(it, bind, peer, binding) }
        is Opening.Settled ->
            when (val made = opening.opened) {
                is Opened.Link -> {
                    val source = made.closedIfThrown { sourceOf(links, made, bind, peer, buffers, batching, binding) }
                    BesideLink.Made(made, source)
                }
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
