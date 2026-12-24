package com.ditchoom.udp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.LinkFragmentation
import com.ditchoom.io.datagram.LinkWaits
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
@SubclassOptInRequired(InternalDatagramLoopApi::class)
@MustUseReturnValues
interface DatagramEngine {
    /** How the loop of many links waits for this engine's ([DatagramLoop]). */
    @InternalLinkLoopApi
    val linksWaitBy: LinksWaitBy get() = LinksWaitBy.Descriptor

    /** Opens the socket [spec] describes, or says why it could not. It may wait for the platform, so never call it on a loop. */
    fun open(spec: LinkSpec): Opened

    /**
     * As [open], and never waits: the one way to open a socket on a loop's thread, where a wait holds up every link of the loop. An engine
     * whose platform takes its time answers [Opening.Arriving]; one whose [open] never waits answers [Opening.Settled] with it. It has no
     * default, so that each engine says which of the two it is.
     */
    fun openWithoutWaiting(spec: LinkSpec): Opening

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
@InternalLinkLoopApi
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

/** What a [DatagramEngine.openWithoutWaiting] did. */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class)
sealed interface Opening {
    /** The socket is open or refused: nothing was waited for. */
    @Value
    class Settled(
        val opened: Opened,
    ) : Opening

    /** The platform is still making the socket: [making] says when it is done. */
    @Value
    class Arriving(
        val making: LinkInTheMaking,
    ) : Opening
}

/** A socket the platform is still making. Its owner asks [settle] until it answers [Opening.Settled], or gives it up with [abandon]. */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class)
@SubclassOptInRequired(InternalDatagramLoopApi::class)
interface LinkInTheMaking {
    /** What says that [settle] has news. */
    val waits: LinkWaits

    /** What became of the socket by now, without waiting. The engine ends one that never gets ready, as a refusal. */
    fun settle(): Opening

    /** Gives up a socket that did not settle; nothing is told of it afterwards. */
    fun abandon()
}

/**
 * What one socket is to be: where it binds, what it talks to, which network it rides, and how it batches. [of] has a choice for everything
 * but where the socket binds, and each `with` changes one.
 */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class)
class LinkSpec private constructor(
    val bind: LinkBind,
    val peering: Peering,
    val binding: NetworkBinding,
    val buffers: SocketBufferSizes,
    val batching: UdpBatching,
    /** Whether what the link sends may be cut on the way, unless a datagram asks for its own. */
    val fragmentation: Fragmentation,
    /** Who is told what happens to this socket: [Watch.Off] (nothing, no cost) unless the owner watches. Open facts are told by the engine, the rest by the [com.ditchoom.io.datagram.DatagramHost] that hosts the link. */
    val watch: Watch,
    /** The name this socket's facts carry: give the same one to `DatagramHost.add`, so one link's facts share a name. */
    val at: Where.Link,
    /** The hop limit of what the link sends, unless a datagram asks for its own; [HopLimit.Unknown] is the system's. mDNS wants 255. */
    val hopLimit: HopLimit,
) {
    fun withBind(bind: LinkBind): LinkSpec = with(bind = bind)

    fun withPeering(peering: Peering): LinkSpec = with(peering = peering)

    fun withBinding(binding: NetworkBinding): LinkSpec = with(binding = binding)

    fun withBuffers(buffers: SocketBufferSizes): LinkSpec = with(buffers = buffers)

    fun withBatching(batching: UdpBatching): LinkSpec = with(batching = batching)

    fun withFragmentation(fragmentation: Fragmentation): LinkSpec = with(fragmentation = fragmentation)

    fun withWatch(watch: Watch): LinkSpec = with(watch = watch)

    fun withAt(at: Where.Link): LinkSpec = with(at = at)

    fun withHopLimit(hopLimit: HopLimit): LinkSpec = with(hopLimit = hopLimit)

    private fun with(
        bind: LinkBind = this.bind,
        peering: Peering = this.peering,
        binding: NetworkBinding = this.binding,
        buffers: SocketBufferSizes = this.buffers,
        batching: UdpBatching = this.batching,
        fragmentation: Fragmentation = this.fragmentation,
        watch: Watch = this.watch,
        at: Where.Link = this.at,
        hopLimit: HopLimit = this.hopLimit,
    ): LinkSpec = LinkSpec(bind, peering, binding, buffers, batching, fragmentation, watch, at, hopLimit)

    @InternalDatagramLoopApi
    companion object {
        /** Bound at [bind], for any peer, on the default route, batching as the kernel offers, watched by nobody. */
        fun of(bind: LinkBind): LinkSpec =
            LinkSpec(
                bind,
                Peering.AnyPeer,
                NetworkBinding.DefaultRoute,
                SocketBufferSizes.PlatformDefault,
                UdpBatching.Newest,
                Fragmentation.Allowed,
                Watch.Off,
                Where.Link("udp"),
                HopLimit.Unknown,
            )
    }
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
@SubclassOptInRequired(InternalDatagramLoopApi::class)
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

/** The fact of a socket that was set to [asked], or was not opened. */
@OptIn(InternalIoApi::class)
internal fun setTo(asked: Fragmentation): LinkFragmentation =
    when (asked) {
        Fragmentation.Allowed -> LinkFragmentation.Allowed
        Fragmentation.Forbidden -> LinkFragmentation.Forbidden
    }
