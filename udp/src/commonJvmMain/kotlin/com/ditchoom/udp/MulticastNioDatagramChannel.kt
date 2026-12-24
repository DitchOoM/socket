package com.ditchoom.udp

import com.ditchoom.address.SocketAddress
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.PlatformDetail
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketOption
import java.net.StandardSocketOptions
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

    override suspend fun joinGroup(membership: MulticastMembership) {
        val group = membership.group.toInetAddress()
        val nif = resolveInterface(membership.networkInterface, group)
        val key = MembershipPair(group, nif.index)
        try {
            // NIO has no all-interfaces join: a concrete NetworkInterface is required.
            val membershipKey = channel.join(group, nif)
            memberships[key] = membershipKey
        } catch (t: Throwable) {
            throw MulticastException.JoinFailed(
                membership.group,
                membership.networkInterface,
                MulticastFault.Rejected(PlatformDetail.of(t.message)),
                t,
            )
        }
    }

    override suspend fun leaveGroup(membership: MulticastMembership) {
        val group = membership.group.toInetAddress()
        val nif = resolveInterface(membership.networkInterface, group)
        val membershipKey =
            memberships.remove(MembershipPair(group, nif.index))
                ?: throw MulticastException.LeaveFailed(membership.group, membership.networkInterface, MulticastFault.NotJoined)
        try {
            membershipKey.drop()
        } catch (t: Throwable) {
            throw MulticastException.LeaveFailed(
                membership.group,
                membership.networkInterface,
                MulticastFault.Rejected(PlatformDetail.of(t.message)),
                t,
            )
        }
    }

    override suspend fun setTimeToLive(hops: HopLimitPreference.Hops) {
        setOption(StandardSocketOptions.IP_MULTICAST_TTL, hops.value, MulticastOperation.SetTimeToLive)
    }

    override suspend fun setLoopback(loopback: MulticastLoopback) =
        // NIO normalizes IP_MULTICAST_LOOP so `true` means loopback ENABLED (the raw setsockopt sense is
        // inverted; the JDK hides that). Enabled is the kernel default and what same-host tests need.
        setOption(StandardSocketOptions.IP_MULTICAST_LOOP, loopback == MulticastLoopback.Delivered, MulticastOperation.SetLoopback)

    override suspend fun setOutboundInterface(networkInterface: MulticastInterface) {
        // Default resolves to a concrete multicast-capable interface (NIO's IP_MULTICAST_IF has no "any").
        val nif = resolveInterface(networkInterface, group = null)
        setOption(StandardSocketOptions.IP_MULTICAST_IF, nif, MulticastOperation.SetOutboundInterface)
    }

    private fun <T> setOption(
        option: SocketOption<T>,
        value: T,
        operation: MulticastOperation,
    ) {
        try {
            channel.setOption(option, value)
        } catch (t: Throwable) {
            throw MulticastException.OptionFailed(operation, PlatformDetail.of(t.message), t)
        }
    }

    /**
     * Resolve a [MulticastInterface] to a concrete [NetworkInterface]. [Default] returns a sensible
     * multicast-capable interface for [group]'s family (a real up NIC if one exists, else loopback) — NIO
     * `join` cannot take "any". A missing named/indexed interface is a typed [MulticastException.NoSuchInterface].
     */
    private fun resolveInterface(
        iface: MulticastInterface,
        group: InetAddress?,
    ): NetworkInterface =
        try {
            when (iface) {
                is MulticastInterface.ByName ->
                    NetworkInterface.getByName(iface.name)
                        ?: throw MulticastException.NoSuchInterface(iface)
                is MulticastInterface.ByIndex ->
                    NetworkInterface.getByIndex(iface.index)
                        ?: throw MulticastException.NoSuchInterface(iface)
                MulticastInterface.Default -> defaultMulticastInterface(group)
            }
        } catch (e: SocketException) {
            throw MulticastException.NoSuchInterface(iface)
        }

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

    private fun defaultMulticastInterface(group: InetAddress?): NetworkInterface {
        val wantV6 = group?.let { it is java.net.Inet6Address } ?: false
        // Android answers null where the JDK throws: a process with no interface at all.
        val all = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()

        fun NetworkInterface.hasFamily(): Boolean = inetAddresses.asSequence().any { (it is java.net.Inet6Address) == wantV6 }

        val candidates = all.filter { it.isUpAndMulticast() }
        return candidates.firstOrNull { !it.isLoopbackOrGone() && it.hasFamily() }
            ?: candidates.firstOrNull { it.isLoopbackOrGone() }
            ?: candidates.firstOrNull()
            ?: throw MulticastException.NoSuchInterface(MulticastInterface.Default)
    }

    private fun SocketAddress.toInetAddress(): InetAddress = toInetSocketAddress().address

    /** By the interface's index: two [NetworkInterface]s of one interface are unequal once it has gained or lost an address. */
    private data class MembershipPair(
        val group: InetAddress,
        val interfaceIndex: Int,
    )
}
