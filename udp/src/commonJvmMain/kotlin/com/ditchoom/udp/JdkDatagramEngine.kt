package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LinkFragmentation
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketOption
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.nio.channels.DatagramChannel
import java.nio.channels.UnsupportedAddressTypeException

/**
 * The engine over the JDK's non-blocking [DatagramChannel]: JVM, Android and Windows, with no native library. It opens one
 * socket per [open], as a [JdkDatagramLink] one datagram per call, whose [com.ditchoom.io.datagram.DatagramLink.waits] is the
 * channel for the loop's selector.
 *
 * Multicast groups ([LinkBind.Group]) it joins per interface, any-source and source-specific, and shares a well-known group's port with
 * what the system has on it. The channel does not tell which group or interface a datagram came by ([com.ditchoom.io.datagram.LinkTells] is
 * empty): a link joined to one group on one interface knows both anyway. Interface and hop limit of a datagram to a group are socket
 * options, set when they differ from the last one's; a datagram that names no interface goes by the one named last.
 *
 * What it does not do, and says so when asked: IPv6 without IPv4 ([DatagramRefusal.Address.DualStackOnly]; a group link of IPv6 drops
 * what comes from IPv4 itself), a hop limit of its own for a link that joins no groups ([DatagramRefusal.LinkRefusal.Broken.Unsupported]: the JDK has no
 * option for it), [NetworkBinding] other than the default route ([DatagramRefusal.Pin.Unpinnable]),
 * and a second socket beside the first ([Beside.Unsupported]). Batching is always one datagram per
 * call, whatever [UdpBatching] says. [Fragmentation.Forbidden] sets the JDK's `IP_DONTFRAGMENT` where the JDK has it and is otherwise
 * not applied; the socket still opens.
 *
 * [factory] gives the one slot-sized scratch a full receive pass needs for its last slot, and nothing else.
 */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class, InternalSocketApi::class)
class JdkDatagramEngine internal constructor(
    private val factory: BufferFactory,
    private val maxCachedPeers: Int,
    private val limits: InterfaceLimits,
) : DatagramEngine {
    constructor(
        factory: BufferFactory = BufferFactory.Default,
        /** How many peers' addresses each link keeps to send to, before it starts over: the JDK's own object, made of a [PeerKey] once. */
        maxCachedPeers: Int = 256,
    ) : this(factory, maxCachedPeers, jdkInterfaceLimits)

    override fun networkChanged() = limits.changed()

    override val linksWaitBy: LinksWaitBy get() = LinksWaitBy.Channel

    override fun open(spec: LinkSpec): Opened = openSocket(spec).told(spec)

    override fun openWithoutWaiting(spec: LinkSpec): Opening = Opening.Settled(open(spec))

    private fun openSocket(spec: LinkSpec): Opened {
        if (spec.binding != NetworkBinding.DefaultRoute) return Opened.Refused(DatagramRefusal.Pin.Unpinnable)
        val check = checked(spec)
        if (check is SpecCheck.Refused) return Opened.Refused(check.refusal)
        val bind = spec.bind
        if (bind is LinkBind.Wildcard && bind.stack == WildcardStack.V6) return Opened.Refused(DatagramRefusal.Address.DualStackOnly)
        if (bind !is LinkBind.Group && spec.hopLimit != HopLimit.Unknown) {
            return Opened.Refused(DatagramRefusal.LinkRefusal.Broken.Unsupported)
        }
        val peer = (spec.peering as? Peering.OnePeer)?.peer?.toInetSocketAddress()
        val drawn = DualStackPorts.ofThisHost == DualStackPorts.HeldInIpv6Alone && bind.isDualStack() && peer == null
        val first =
            when (val made = if (drawn) dualStackOnDarwin(spec) else open(spec, bind, peer)) {
                is MadeChannel.Failed -> return Opened.Refused(made.refusal.forOpen())
                is MadeChannel.Ready -> made.channel
            }
        // A reopened socket holds the same address and port the first one was given, even when the first asked for any port.
        val again = bind.heldAt(localOf(first))
        return linkOver(first, connectedTo = peer, spec) { old ->
            old.close()
            openChannel(spec, again, peer)
        }
    }

    private fun open(
        spec: LinkSpec,
        bind: LinkBind,
        peer: InetSocketAddress?,
    ): MadeChannel =
        try {
            MadeChannel.Ready(openChannel(spec, bind, peer))
        } catch (e: IOException) {
            MadeChannel.Failed(refusalOf(e, 0))
        } catch (e: UnsupportedAddressTypeException) {
            MadeChannel.Failed(DatagramRefusal.Address.FamilyUnsupported)
        } catch (e: UnsupportedOperationException) {
            MadeChannel.Failed(DatagramRefusal.Address.FamilyUnsupported)
        }

    private fun dualStackOnDarwin(spec: LinkSpec): MadeChannel =
        drawnFromIpv4Table(
            spec.bind.address().port,
            probe = { port ->
                when (val probe = open(LinkSpec.of(spec.bind), LinkBind.Wildcard.of(WildcardStack.V4).withPort(port), peer = null)) {
                    is MadeChannel.Failed -> Ipv4Table.Refused(probe.refusal)
                    is MadeChannel.Ready -> Ipv4Table.Free(localOf(probe.channel).port.also { probe.channel.close() })
                }
            },
            refused = { MadeChannel.Failed(it) },
            inUse = { it is MadeChannel.Failed && it.refusal == DatagramRefusal.Address.InUse },
            bind = { open(spec, LinkBind.Wildcard.of(WildcardStack.Dual).withPort(it), peer = null) },
        )

    private fun localOf(channel: DatagramChannel): PeerKey = (channel.localAddress as? InetSocketAddress)?.toPeerKey() ?: PeerKey.Unknown

    /** What opening one channel came to. */
    private sealed interface MadeChannel {
        class Ready(
            val channel: DatagramChannel,
        ) : MadeChannel

        class Failed(
            val refusal: DatagramRefusal,
        ) : MadeChannel
    }

    /**
     * A link over [channel], which the caller opened and set up itself (bound, non-blocking, with its own pin, DF and buffer
     * policy), for an owner that keeps that policy and wants only the link. [reopening] closes the channel it is given and opens
     * the next one on the same address, as [LinkPaths.reopen] asks; it may throw [IOException].
     */
    fun adopt(
        channel: DatagramChannel,
        reopening: (DatagramChannel) -> DatagramChannel,
    ): Opened.Link = linkOver(channel, connectedTo = channel.remoteAddress as? InetSocketAddress, adoptedSpec(channel), reopening)

    /**
     * A link over [channel] as [adopt] makes it, for an owner that never has the link re-opened in place (it moves to a socket
     * of a port of its own instead): a [LinkPaths.reopen] of it is refused.
     */
    fun adopt(channel: DatagramChannel): Opened.Link =
        adopt(channel) { throw IOException("this link is never re-opened in place: its owner moves to a new socket") }

    /** What is known of a channel its owner opened: where it is bound. */
    private fun adoptedSpec(channel: DatagramChannel): LinkSpec = LinkSpec.of(LinkBind.At(localOf(channel)))

    private fun linkOver(
        first: DatagramChannel,
        connectedTo: InetSocketAddress?,
        spec: LinkSpec,
        reopening: (DatagramChannel) -> DatagramChannel,
    ): Opened.Link {
        val granted = grantedOf(first)
        val local = localOf(first)
        val link =
            JdkDatagramLink(
                initial = first,
                reopening = reopening,
                connected = connectedTo != null,
                factory = factory,
                maxCachedPeers = maxCachedPeers,
                spec = spec,
                limits = limits,
                local = local,
            )
        return Opened.Link(link, JdkLinkPaths(link), link.groups, local, granted)
    }

    /** The channel bound as [bind] says; a host without IPv6 has IPv4 for a bind of both. */
    private fun openChannel(
        spec: LinkSpec,
        bind: LinkBind,
        peer: InetSocketAddress?,
    ): DatagramChannel {
        val asked = bind.address()
        // The address follows the channel that was opened: a dual-stack bind on a host without IPv6 ends in an IPv4 one.
        var address = asked
        val channel =
            if (asked.family == PeerFamily.V4) {
                DatagramChannel.open(StandardProtocolFamily.INET)
            } else {
                try {
                    DatagramChannel.open(StandardProtocolFamily.INET6)
                } catch (noIpv6: UnsupportedOperationException) {
                    if (!bind.isDualStack()) throw noIpv6
                    address = PeerKey.v4(asked.port, 0L)
                    DatagramChannel.open(StandardProtocolFamily.INET)
                }
            }
        var ready = false
        try {
            val sizes = spec.buffers
            if (sizes is SocketBufferSizes.Sized) {
                channel.setOption(StandardSocketOptions.SO_RCVBUF, sizes.receive.inWholeBytes.toInt())
                channel.setOption(StandardSocketOptions.SO_SNDBUF, sizes.send.inWholeBytes.toInt())
            }
            if (spec.fragmentation == Fragmentation.Forbidden) forbidFragmentation(channel)
            if (bind is LinkBind.Group) setUpGroups(channel, bind, spec.hopLimit)
            // Named in full, a wildcard too: `InetSocketAddress(port)` is the IPv6 wildcard on Android, which an IPv4 channel does not take.
            val local = address.toInetSocketAddress()
            val shares = bind is LinkBind.Group && bind.sharing == GroupPort.Shared
            if (shares) {
                bindShared(address.port, pickedPortOfThisHost, share = { share(channel) }, bind = { channel.bind(local) })
            } else {
                channel.bind(local)
            }
            if (peer != null) channel.connect(peer)
            channel.configureBlocking(false)
            ready = true
            return channel
        } finally {
            if (!ready) channel.close()
        }
    }

    /** Lets other sockets that ask for it too hold this one's port. */
    private fun share(channel: DatagramChannel) {
        enable(channel, StandardSocketOptions.SO_REUSEADDR)
        // Found by name: Windows has no such option, and Android before 13 not even the JDK's constant for it. There SO_REUSEADDR
        // alone shares the port.
        channel.supportedOptions().firstOrNull { it.name() == "SO_REUSEPORT" }?.let { enable(channel, it) }
    }

    private fun setUpGroups(
        channel: DatagramChannel,
        bind: LinkBind.Group,
        hops: HopLimit,
    ) {
        channel.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, bind.loop == GroupLoop.HearOwn)
        hops.fold(known = { channel.setOption(StandardSocketOptions.IP_MULTICAST_TTL, it) }, unknown = {})
    }

    private fun grantedOf(channel: DatagramChannel): GrantedSocketBuffers =
        try {
            GrantedSocketBuffers.Granted(
                send = channel.getOption(StandardSocketOptions.SO_SNDBUF).bytes,
                receive = channel.getOption(StandardSocketOptions.SO_RCVBUF).bytes,
            )
        } catch (unreported: IOException) {
            GrantedSocketBuffers.NotReported
        }

    /** Sets a boolean [option] on; the option's own type says what "on" is. */
    private fun <T> enable(
        channel: DatagramChannel,
        option: SocketOption<T>,
    ) {
        channel.setOption(option, option.type().cast(true))
    }

    /** Sets DF through the JDK's `IP_DONTFRAGMENT`. */
    private fun forbidFragmentation(channel: DatagramChannel) {
        for (option in dontFragmentOptions(channel)) {
            try {
                enable(channel, option)
            } catch (refused: IOException) {
                // The option is there but this socket will not take it: it sends without DF, and the link says so.
            } catch (unsupported: UnsupportedOperationException) {
                // As above.
            }
        }
    }
}

/**
 * This engine's one socket and no second beside it, except a re-open of the first on the same address. [reopen] is the
 * loop's, with the channel out of its selector: a channel still registered is not closed until its key is deregistered,
 * and the new one binds the same port.
 */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class, InternalSocketApi::class)
internal class JdkLinkPaths(
    private val link: JdkDatagramLink,
) : LinkPaths {
    override fun openBeside(
        local: PeerKey,
        binding: NetworkBinding,
    ): Beside = Beside.Unsupported

    override fun settleBeside(): Beside = Beside.Unsupported

    override fun promote() = Unit

    override fun reopen(): Reopened = link.reopen()

    override fun closeSecond() = Unit
}

/** The JDK's DF option, found by name because it is not in every JDK and Android level: none or one. */
private fun dontFragmentOptions(channel: DatagramChannel): List<SocketOption<*>> =
    channel.supportedOptions().filter { it.name() == "IP_DONTFRAGMENT" }

/** What [channel] says it was set to; a runtime without the option leaves it to the system and does not say. */
@OptIn(InternalIoApi::class)
internal fun fragmentationOf(channel: DatagramChannel): LinkFragmentation {
    for (option in dontFragmentOptions(channel)) {
        try {
            return if (channel.getOption(option) == true) LinkFragmentation.Forbidden else LinkFragmentation.Allowed
        } catch (unreported: IOException) {
            break
        } catch (unsupported: UnsupportedOperationException) {
            break
        }
    }
    return LinkFragmentation.Unsaid
}
