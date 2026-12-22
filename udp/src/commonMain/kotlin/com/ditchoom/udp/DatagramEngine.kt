package com.ditchoom.udp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding

/**
 * What opens [DatagramLink]s on one platform: one engine per platform, behind the one seam QUIC and plain UDP both run
 * on. An engine is chosen explicitly by whoever opens the link; nothing falls back from one engine to another.
 */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class, InternalSocketApi::class)
interface DatagramEngine {
    /** How the loop of many links waits for this engine's ([DatagramLoop]). */
    val linksWaitBy: LinksWaitBy get() = LinksWaitBy.Descriptor

    /** Opens the socket [spec] describes, or says why it could not. */
    fun open(spec: LinkSpec): Opened

    /**
     * The device's network changed, as whoever watches it says: what the engine keeps of the host's interfaces for its links' payload limits
     * is read again by the next link that asks. A link that knows its limit keeps it until it is re-opened. The interfaces a JDK group link
     * sends by are looked up again too; without this word only when a group is joined on one, or the system refuses it. An engine that keeps
     * nothing has nothing to do.
     */
    fun networkChanged() = Unit
}

/** What a loop watches an engine's links by. A link that calls back (Network.framework) needs neither, and runs on either loop. Closed. */
@InternalDatagramLoopApi
enum class LinksWaitBy {
    /** A descriptor, watched by qnet's own poller (kqueue, epoll). */
    Descriptor,

    /** A JDK channel, watched by a selector. */
    Channel,
}

/** What a [DatagramEngine.open] did. */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class)
sealed interface Opened {
    /**
     * The socket is open: [link] sends and receives, [paths] opens a second beside it while a client moves, and [groups] joins multicast
     * groups (on a [LinkBind.Group]). [local] is the address the socket is bound to (the port the system chose, when port 0 was asked), and [granted] is
     * what the system gave for the buffer sizes [LinkSpec.buffers] asked for.
     */
    @Value
    class Link(
        val link: DatagramLink,
        val paths: LinkPaths,
        val groups: LinkGroups,
        val local: PeerKey,
        val granted: GrantedSocketBuffers,
    ) : Opened

    @Value
    class Refused(
        val refusal: DatagramRefusal.OpenRefusal,
    ) : Opened
}

/**
 * What one socket is to be: where it binds, what it talks to, which network it rides, and how it batches. Nothing in it
 * is optional by absence: each choice is a value.
 */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class)
class LinkSpec(
    val bind: LinkBind,
    val peering: Peering,
    val binding: NetworkBinding,
    val share: PortShare,
    val buffers: SocketBufferSizes,
    val batching: UdpBatching,
    val fragmentation: Fragmentation,
    /** Who is told what happens to this socket: [Watch.Off] (nothing, no cost) unless the owner watches. Open facts are told by the engine, the rest by the [com.ditchoom.io.datagram.DatagramHost] that hosts the link. */
    val watch: Watch = Watch.Off,
    /** The name this socket's facts carry: give the same one to `DatagramHost.add`, so one link's facts share a name. */
    val at: Where.Link = Where.Link("udp"),
    /** The hop limit of what the link sends, unless a datagram asks for its own; [HopLimit.Unknown] is the system's. */
    val hopLimit: HopLimit = HopLimit.Unknown,
) {
    /** This spec with another [bind] and [batching]: for an engine that narrows what it was asked before another opens it. */
    internal fun with(
        bind: LinkBind = this.bind,
        batching: UdpBatching = this.batching,
    ): LinkSpec = LinkSpec(bind, peering, binding, share, buffers, batching, fragmentation, watch, at, hopLimit)
}

/** Who a socket talks to. */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class)
sealed interface Peering {
    /** Any peer: each send names its target, each receive names its sender. */
    data object AnyPeer : Peering

    /** One [peer]: the kernel filters to it and reports its ICMP errors. */
    @Value
    class OnePeer(
        val peer: PeerKey,
    ) : Peering
}

/** How a socket holds its port. */
@InternalDatagramLoopApi
enum class PortShare {
    /** The socket is the only one on the port. */
    Alone,

    /** The socket sits beside a wildcard listener on the same port (a server's per-address sibling). */
    BesideWildcard,
}

/** The kernel buffers a socket asks for. */
@InternalDatagramLoopApi
sealed interface SocketBufferSizes {
    /** The platform's own. */
    data object PlatformDefault : SocketBufferSizes

    /** [send] and [receive] bytes, which the kernel may round or cap. */
    @Value
    class Sized(
        val send: ByteCount,
        val receive: ByteCount,
    ) : SocketBufferSizes
}

/**
 * The second socket a client opens beside the carrying one while it moves to another network: the mechanics every
 * user of a link gets. The protocol decides which network, when, and whether to move; the link only carries it out.
 */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class, InternalSocketApi::class)
interface LinkPaths {
    /** Opens a socket beside the carrying one, bound to [local] and pinned as [binding] says; a second still open is closed first. */
    fun openBeside(
        local: PeerKey,
        binding: NetworkBinding,
    ): Beside

    /** Each pass while [openBeside] answered [Beside.Arriving]: whether the second socket is ready. */
    fun settleBeside(): Beside

    /** The second socket carries from now on; the old one is left, receive-only. */
    fun promote()

    /** Closes the same 4-tuple's socket and opens one on the network that carries that address now. */
    fun reopen(): Reopened

    /** Closes the second socket: the one being made, or a left one. */
    fun closeSecond()
}

/** What an [LinkPaths.openBeside] did. */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class)
sealed interface Beside {
    /** A second socket is bound to [local]; the carrying one is unchanged. */
    @Value
    class Opened(
        val local: PeerKey,
    ) : Beside

    /** No socket could be opened: the carrying one is unchanged. */
    @Value
    class Refused(
        val refusal: DatagramRefusal.OpenRefusal,
    ) : Beside

    /** A socket is being made without waiting: [LinkPaths.settleBeside] says when it is ready. */
    data object Arriving : Beside

    /** This kind of socket follows the device's paths by itself: no second one is opened. */
    data object Unsupported : Beside

    /** This kind of socket cannot be pinned to the network asked for. */
    data object Unpinnable : Beside
}

/** What a [LinkPaths.reopen] did. */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class)
sealed interface Reopened {
    /** A new socket holds the same local address and port. */
    data object SameEndpoint : Reopened

    /** The link was closed before: there is nothing to open again, and nothing was opened. */
    data object LinkClosed : Reopened

    /** No socket could be opened there again: the old one is closed. */
    @Value
    class Refused(
        val refusal: DatagramRefusal.OpenRefusal,
    ) : Reopened
}
