package com.ditchoom.udp

import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Stack
import com.ditchoom.address.Zone
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.OutOfRange
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.RangedValue
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding

/** The address stack a wildcard bind takes. Closed. */
@InternalDatagramLoopApi
enum class WildcardStack {
    /** One socket for IPv4 and IPv6 where the host has both, else IPv4. It owns its port in both, or the open is refused. */
    Dual,

    /** IPv4 alone. */
    V4,

    /** IPv6 alone (`IPV6_V6ONLY`): the port's IPv4 half stays free for another socket. */
    V6,
}

/** The one address family of a link that joins multicast groups. Closed: a group is of one family, and so is the socket that joins it. */
@InternalDatagramLoopApi
enum class GroupStack { V4, V6 }

/** Whether a link that joins groups has its port to itself. Closed. */
@InternalDatagramLoopApi
enum class GroupPort {
    /** The socket is the only one on the port. */
    Alone,

    /**
     * Beside other sockets of the same port that share it too, of this process or any other: a well-known group's port the system's own
     * service holds already (mDNS, 5353). Each of them hears every datagram to a group it joined; a datagram to one host goes to one of
     * them, of the system's choice.
     */
    Shared,
}

/** Whether what a link sends to a group is also heard on this host. Closed. */
@InternalDatagramLoopApi
enum class GroupLoop {
    /** Members of the group on this host hear it, this link too if it is one. */
    HearOwn,

    /**
     * Nobody on this host hears it. Not so on Linux's loopback interface, which gives back whatever is sent out of it. On Windows it is the
     * hearing socket that is asked, so there this link hears nothing of this host's.
     */
    Silent,
}

/** Where a link's socket binds, and what kind of socket that makes it. There is no key that means "wildcard" by being empty. */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class)
sealed interface LinkBind {
    /** Every local address of [stack] on [port] (zero: the system draws). */
    @Value
    class Wildcard(
        val stack: WildcardStack,
        val port: Int = 0,
    ) : LinkBind {
        init {
            if (port !in PORTS) throw OutOfRange(RangedValue.Port, port.toLong())
        }
    }

    /** The one local address [end] (its port zero: the system draws). */
    @Value
    class At(
        val end: PeerKey,
    ) : LinkBind

    /**
     * Every local address of [stack] on [port], as a link that joins multicast groups ([Opened.Link.groups]). Only such a link can share its
     * port ([sharing]), and only it hears groups.
     */
    @Value
    class Group(
        val stack: GroupStack,
        val port: Int = 0,
        val sharing: GroupPort = GroupPort.Alone,
        val loop: GroupLoop = GroupLoop.HearOwn,
    ) : LinkBind {
        init {
            if (port !in PORTS) throw OutOfRange(RangedValue.Port, port.toLong())
        }
    }

    private companion object {
        val PORTS = 0..65535
    }
}

/** The address a socket for this binds: the dual-stack wildcard is IPv6's. */
@OptIn(InternalIoApi::class)
internal fun LinkBind.address(): PeerKey =
    when (this) {
        is LinkBind.At -> end
        is LinkBind.Wildcard -> if (stack == WildcardStack.V4) PeerKey.v4(port, 0L) else PeerKey.v6(port, 0L, 0L)
        is LinkBind.Group -> if (stack == GroupStack.V4) PeerKey.v4(port, 0L) else PeerKey.v6(port, 0L, 0L)
    }

/** This bind on the port of [local], which the system gave it: what a socket that replaces the first one binds. */
@OptIn(InternalIoApi::class)
internal fun LinkBind.heldAt(local: PeerKey): LinkBind =
    when (this) {
        is LinkBind.At -> LinkBind.At(local)
        is LinkBind.Wildcard ->
            // A dual-stack bind that got IPv4 (the host has no IPv6) gets it again.
            LinkBind.Wildcard(if (local.family == PeerFamily.V4) WildcardStack.V4 else stack, local.port)
        is LinkBind.Group -> LinkBind.Group(stack, local.port, sharing, loop)
    }

/** Whether this is the wildcard of both families. */
internal fun LinkBind.isDualStack(): Boolean = this is LinkBind.Wildcard && stack == WildcardStack.Dual

/** The bind a datagram engine takes for a caller's [BindTo]. A zone by name has no index yet, so the address goes without one. */
@OptIn(InternalIoApi::class, InternalDatagramLoopApi::class)
internal fun BindTo.toLinkBind(): LinkBind {
    val number =
        when (val p = port) {
            LocalPort.Ephemeral -> 0
            is LocalPort.At -> p.port.number
        }
    return when (val a = address) {
        is BindAddress.AnyAddress ->
            LinkBind.Wildcard(
                when (a.stack) {
                    Stack.Dual -> WildcardStack.Dual
                    Stack.V4Only -> WildcardStack.V4
                    Stack.V6Only -> WildcardStack.V6
                },
                number,
            )
        is BindAddress.Loopback ->
            LinkBind.At(if (a.family == IpFamily.V4) PeerKey.v4(number, LOOPBACK_V4) else PeerKey.v6(number, 0L, 1L))
        is BindAddress.At ->
            LinkBind.At(
                when (val ip = a.address) {
                    is IpAddress.V4 -> PeerKey.v4(number, ip.bits.toUInt())
                    is IpAddress.V6 ->
                        when (val zone = ip.zone) {
                            is Zone.Index -> PeerKey.v6(number, ip.hi, ip.lo, zone.index.value.toInt())
                            Zone.None, is Zone.Named -> PeerKey.v6(number, ip.hi, ip.lo)
                        }
                },
            )
    }
}

private const val LOOPBACK_V4 = 0x7F000001L

/** Builds a [LinkSpec]: every choice has a default except where the socket binds. */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class, InternalSocketApi::class, ExperimentalSansIoApi::class)
class LinkSpecBuilder(
    private val bind: LinkBind,
) {
    private var peering: Peering = Peering.AnyPeer
    private var binding: NetworkBinding = NetworkBinding.DefaultRoute
    private var share: PortShare = PortShare.Alone
    private var buffers: SocketBufferSizes = SocketBufferSizes.PlatformDefault
    private var batching: UdpBatching = UdpBatching.Newest
    private var fragmentation: Fragmentation = Fragmentation.Allowed
    private var watch: Watch = Watch.Off
    private var at: Where.Link = Where.Link("udp")
    private var hopLimit: HopLimit = HopLimit.Unknown

    fun peering(value: Peering) = apply { peering = value }

    fun binding(value: NetworkBinding) = apply { binding = value }

    fun share(value: PortShare) = apply { share = value }

    fun buffers(value: SocketBufferSizes) = apply { buffers = value }

    fun batching(value: UdpBatching) = apply { batching = value }

    fun fragmentation(value: Fragmentation) = apply { fragmentation = value }

    /** The TTL or hop limit of what the link sends and that asks for none itself; [HopLimit.Unknown] is the system's own. mDNS wants 255. */
    fun hopLimit(value: HopLimit) = apply { hopLimit = value }

    fun watch(value: Watch) = apply { watch = value }

    fun at(value: Where.Link) = apply { at = value }

    fun build(): LinkSpec = LinkSpec(bind, peering, binding, share, buffers, batching, fragmentation, watch, at, hopLimit)
}
