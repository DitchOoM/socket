package com.ditchoom.udp

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.IpKind
import com.ditchoom.address.SocketAddress
import com.ditchoom.address.kind
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DropsWhatIsCut
import com.ditchoom.transport.datagram.HopLimitPreference
import com.ditchoom.transport.datagram.TellsWhenGone
import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketOption
import java.net.StandardSocketOptions
import java.nio.channels.ClosedChannelException
import java.nio.channels.MembershipKey
import java.nio.channels.DatagramChannel as NioChannel

/**
 * JVM/Android [MulticastDatagramChannel]. The data plane (`receive`/`send`/`close`/`localAddress`) is a
 * plain [AnyPeerNioDatagramChannel] over the same [NioChannel] (delegated via `by base` — multicast is
 * inherently addressed: sends name the group); this class adds only the NIO multicast control plane —
 * [NioChannel.join] → [MembershipKey] and the `IP_MULTICAST_*` socket options. The channel MUST have been
 * opened with a [java.net.StandardProtocolFamily] (see [UdpSocket.bindMulticast]) or `join` would throw;
 * that is exactly why multicast is a distinct construction, not a flag on an already-open unicast socket.
 *
 * Membership keys are tracked by (group, interface) so [leaveGroup] can drop the right one; [close]
 * (delegated to [base]) closes the channel, which the JDK auto-drops all memberships on.
 */
@ExperimentalDatagramApi
internal class MulticastNioDatagramChannel(
    private val channel: NioChannel,
    private val base: AnyPeerNioDatagramChannel,
) : MulticastDatagramChannel,
    AnyPeerDatagramChannel by base,
    TellsWhenGone by base,
    DropsWhatIsCut by base {
    /** (group address, interface) → live membership, so a leave targets the exact join. */
    private val memberships = mutableMapOf<MembershipPair, MembershipKey>()

    override val capabilities: DatagramCapabilities = base.capabilities.withMulticast()

    override suspend fun joinGroup(membership: MulticastMembership): Outcome<Unit, MulticastRefused> {
        if (!channel.isOpen) return Outcome.failed(MulticastRefused.ChannelClosed(MulticastOperation.JoinGroup))
        if (membership.group.ip.kind != IpKind.Multicast) return Outcome.failed(MulticastRefused.Membership.NotAGroup(membership))
        val group = membership.group.toInetAddress()
        // NIO has no all-interfaces join: a concrete NetworkInterface is required.
        return resolveInterface(membership.networkInterface, group).fold({ join(membership, group, it) }, { Outcome.failed(it) })
    }

    private fun join(
        membership: MulticastMembership,
        group: InetAddress,
        nif: NetworkInterface,
    ): Outcome<Unit, MulticastRefused> {
        val key = MembershipPair(group, nif.index)
        // The JDK answers a second join with the first one's key, where a system says that the socket is a member.
        if (memberships[key]?.isValid == true) return Outcome.failed(MulticastRefused.Membership.AlreadyJoined(membership))
        return try {
            memberships[key] = channel.join(group, nif)
            Outcome.Ok
        } catch (closed: ClosedChannelException) {
            Outcome.failed(MulticastRefused.ChannelClosed(MulticastOperation.JoinGroup))
        } catch (e: IOException) {
            Outcome.failed(
                refusalOfJoin(e).of(
                    membership,
                    MulticastOperation.JoinGroup,
                    PlatformCode.Jdk(e.javaClass.simpleName),
                    PlatformDetail.of(e.message),
                ),
            )
        } catch (unfit: IllegalArgumentException) {
            Outcome.failed(MulticastRefused.Membership.NotAGroup(membership))
        }
    }

    override suspend fun leaveGroup(membership: MulticastMembership): Outcome<Unit, MulticastRefused> {
        if (!channel.isOpen) return Outcome.failed(MulticastRefused.ChannelClosed(MulticastOperation.LeaveGroup))
        if (membership.group.ip.kind != IpKind.Multicast) return Outcome.failed(MulticastRefused.Membership.NotAGroup(membership))
        val group = membership.group.toInetAddress()
        return resolveInterface(membership.networkInterface, group).fold({ leave(membership, group, it) }, { Outcome.failed(it) })
    }

    private fun leave(
        membership: MulticastMembership,
        group: InetAddress,
        nif: NetworkInterface,
    ): Outcome<Unit, MulticastRefused> {
        val joined =
            memberships.remove(MembershipPair(group, nif.index)) ?: return Outcome.failed(MulticastRefused.Membership.NotJoined(membership))
        joined.drop()
        return Outcome.Ok
    }

    override suspend fun setHopLimit(hops: HopLimitPreference.Hops): Outcome<Unit, MulticastRefused> =
        setOption(StandardSocketOptions.IP_MULTICAST_TTL, hops.value, MulticastOperation.SetHopLimit)

    override suspend fun setLoopback(loopback: MulticastLoopback): Outcome<Unit, MulticastRefused> =
        // NIO normalizes IP_MULTICAST_LOOP so `true` means loopback ENABLED (the raw setsockopt sense is
        // inverted; the JDK hides that). Enabled is the kernel default and what same-host tests need.
        setOption(StandardSocketOptions.IP_MULTICAST_LOOP, loopback == MulticastLoopback.Delivered, MulticastOperation.SetLoopback)

    override suspend fun setOutboundInterface(networkInterface: MulticastInterface): Outcome<Unit, MulticastRefused> {
        // Default resolves to a concrete multicast-capable interface (NIO's IP_MULTICAST_IF has no "any").
        return resolveInterface(networkInterface, group = null).fold(
            { setOption(StandardSocketOptions.IP_MULTICAST_IF, it, MulticastOperation.SetOutboundInterface) },
            { Outcome.failed(it) },
        )
    }

    private fun <T> setOption(
        option: SocketOption<T>,
        value: T,
        operation: MulticastOperation,
    ): Outcome<Unit, MulticastRefused> =
        try {
            channel.setOption(option, value)
            Outcome.Ok
        } catch (closed: ClosedChannelException) {
            Outcome.failed(MulticastRefused.ChannelClosed(operation))
        } catch (e: IOException) {
            Outcome.failed(MulticastRefused.OptionFailed(operation, PlatformCode.Jdk(e.javaClass.simpleName), PlatformDetail.of(e.message)))
        }

    /**
     * Resolve a [MulticastInterface] to a concrete [NetworkInterface]. [MulticastInterface.Default] answers a sensible
     * multicast-capable interface for [group]'s family (a real up NIC if one exists, else loopback): NIO `join` cannot take "any".
     */
    private fun resolveInterface(
        iface: MulticastInterface,
        group: InetAddress?,
    ): Outcome<NetworkInterface, MulticastRefused> {
        val found =
            try {
                when (iface) {
                    is MulticastInterface.ByName -> listOfNotNull(NetworkInterface.getByName(iface.name))
                    is MulticastInterface.ByIndex -> byIndex(iface.index)
                    MulticastInterface.Default -> defaultMulticastInterfaces(group)
                }
            } catch (_: SocketException) {
                emptyList() // the host's table could not be read, so nothing in it was found
            }
        return if (found.isEmpty()) Outcome.failed(MulticastRefused.Interface.NotFound(iface)) else Outcome.ok(found.first())
    }

    /** The JDK throws for a number that is no index at all. */
    private fun byIndex(index: InterfaceIndex): List<NetworkInterface> =
        if (index.value in 1..Int.MAX_VALUE.toLong()) listOfNotNull(NetworkInterface.getByIndex(index.value.toInt())) else emptyList()

    /** An interface that vanished since it was listed (the JDK throws [SocketException]) is neither up nor multicast-capable. */
    private fun NetworkInterface.isUpAndMulticast(): Boolean =
        try {
            isUp && supportsMulticast()
        } catch (_: SocketException) {
            false
        }

    private fun NetworkInterface.isLoopbackOrGone(): Boolean =
        try {
            isLoopback
        } catch (_: SocketException) {
            false
        }

    /** The interfaces a group may be received on, the fittest first. */
    private fun defaultMulticastInterfaces(group: InetAddress?): List<NetworkInterface> {
        val wantV6 = group?.let { it is java.net.Inet6Address } ?: false
        // Android answers null where the JDK throws: a process with no interface at all.
        val all = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()

        fun NetworkInterface.hasFamily(): Boolean = inetAddresses.asSequence().any { (it is java.net.Inet6Address) == wantV6 }

        return all.filter { it.isUpAndMulticast() }.sortedBy {
            when {
                it.isLoopbackOrGone() -> 1
                it.hasFamily() -> 0
                else -> 2
            }
        }
    }

    private fun SocketAddress.toInetAddress(): InetAddress = toInetSocketAddress().address

    /** By the interface's index: two [NetworkInterface]s of one interface are unequal once it has gained or lost an address. */
    private data class MembershipPair(
        val group: InetAddress,
        val interfaceIndex: Int,
    )
}
