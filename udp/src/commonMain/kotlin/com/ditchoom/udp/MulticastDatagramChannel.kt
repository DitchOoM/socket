@file:MustUseReturnValues

package com.ditchoom.udp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.SocketAddress
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DatagramCapability
import com.ditchoom.transport.datagram.HopLimitPreference
import com.ditchoom.transport.datagram.Support

/**
 * A UDP [AnyPeerDatagramChannel] that additionally exposes IP **multicast** group control (RFC 1112 /
 * RFC 2710 any-source multicast). Produced only by [UdpSocket.bindMulticast] — a plain [UdpSocket.bind]
 * channel is a bare [AnyPeerDatagramChannel] with no membership surface, so a socket that was never
 * opened for multicast can never be asked to join a group (no impossible states). Its [capabilities]
 * report [DatagramCapabilities.multicast] == `true`.
 *
 * The data plane (`receive`/`send`/`close`) is exactly an [AnyPeerDatagramChannel]'s: a received
 * multicast [datagram][com.ditchoom.io.datagram.ReceivedDatagram] carries the *sender's* unicast address as its `peer`, and
 * sending to a group is an ordinary `send(groupAddress, payload)`. This interface adds only the
 * socket-lifetime control plane that unicast UDP lacks:
 *
 * - [joinGroup] / [leaveGroup] — start / stop receiving a group's datagrams on an interface.
 * - [setHopLimit] — bound how many hops *outbound* multicast may travel (`IP_MULTICAST_TTL` /
 *   `IPV6_MULTICAST_HOPS`).
 * - [setLoopback] — whether datagrams this socket sends to a group it has joined are also delivered
 *   back to this host (`IP_MULTICAST_LOOP`; on by default, which is what same-host tests rely on).
 * - [setOutboundInterface] — which interface *outbound* multicast egresses (`IP_MULTICAST_IF`).
 *
 * Source-specific multicast (SSM, RFC 4607) is not offered; every join is any-source.
 *
 * Threading matches [AnyPeerDatagramChannel]: confine `receive` and `send` each to one coroutine. The
 * control operations are `suspend` so a platform that must hop to a socket-owning dispatcher (Apple) can,
 * but they are cheap `setsockopt`-class calls, not blocking I/O. Every control operation answers an [Outcome], and says why not with
 * a [MulticastRefused]; none throws.
 *
 * A control operation on a closed channel — including one racing the [close] that closes it — never reaches
 * the socket: it answers [MulticastRefused.ChannelClosed]. That is a correctness property, not a
 * convenience. A backend whose control plane names a raw descriptor would otherwise `setsockopt` a
 * descriptor number the OS has already handed to an unrelated socket.
 */
@ExperimentalDatagramApi
@SubclassOptInRequired(InternalSocketApi::class)
interface MulticastDatagramChannel : AnyPeerDatagramChannel {
    /**
     * Begin receiving datagrams sent to [membership]'s group on its interface (`IP_ADD_MEMBERSHIP` /
     * `IPV6_JOIN_GROUP`). Joining a group already joined on the same interface answers [MulticastRefused.Membership.AlreadyJoined] and
     * changes nothing; join distinct interfaces for the same group with distinct [MulticastMembership]s.
     */
    suspend fun joinGroup(membership: MulticastMembership): Outcome<Unit, MulticastRefused>

    /** Stop receiving [membership]'s group on its interface (`IP_DROP_MEMBERSHIP` / `IPV6_LEAVE_GROUP`). */
    suspend fun leaveGroup(membership: MulticastMembership): Outcome<Unit, MulticastRefused>

    /**
     * Set the outbound multicast hop limit to [hops] (`IP_MULTICAST_TTL` / `IPV6_MULTICAST_HOPS`), `0..255` (range-checked
     * when the [HopLimitPreference.Hops] is built, so an out-of-range value never reaches here).
     * `1` (the kernel default) confines traffic to the local subnet; `0` prevents egress past this host.
     */
    suspend fun setHopLimit(hops: HopLimitPreference.Hops): Outcome<Unit, MulticastRefused>

    /**
     * Choose whether this socket's own outbound multicast loops back to the host (`IP_MULTICAST_LOOP`).
     * Default is [MulticastLoopback.Delivered] — required for a sender and a receiver on the *same* host (the same-host test
     * shape) to see each other's group datagrams.
     */
    suspend fun setLoopback(loopback: MulticastLoopback): Outcome<Unit, MulticastRefused>

    /** Select which interface outbound multicast egresses (`IP_MULTICAST_IF`). */
    suspend fun setOutboundInterface(networkInterface: MulticastInterface): Outcome<Unit, MulticastRefused>
}

/** Whether a socket's own outbound multicast is delivered back to the sending host. */
@ExperimentalDatagramApi
enum class MulticastLoopback {
    /** The host's own receivers (including this socket's group membership) see what it sends. */
    Delivered,

    /** The host's own receivers do not see it. */
    Suppressed,
}

/**
 * An any-source multicast group membership: the [group] to receive, and the [networkInterface] to receive
 * it on. The [group]'s [SocketAddress.ip] names the group; its port is ignored, as the receiving port is the channel's own.
 */
@Value
@ExperimentalDatagramApi
class MulticastMembership private constructor(
    val group: SocketAddress,
    val networkInterface: MulticastInterface,
) {
    /** This membership received on [networkInterface]. */
    fun withNetworkInterface(networkInterface: MulticastInterface): MulticastMembership = MulticastMembership(group, networkInterface)

    @ExperimentalDatagramApi
    companion object {
        /** The membership of [group] on the kernel's default interface ([MulticastInterface.Default]). */
        fun of(group: SocketAddress): MulticastMembership = MulticastMembership(group, MulticastInterface.Default)
    }
}

/**
 * Which network interface a multicast operation targets. Kept a small sealed set so an unsupported form
 * fails to compile rather than at runtime:
 *
 * - [Default] — let the kernel pick from the routing table (`INADDR_ANY` / interface index `0`). Fully
 *   supported on every platform; the common case.
 * - [ByName] — an OS interface name, e.g. `"en0"` (Apple) / `"eth0"` (Linux). Resolved to an index /
 *   address per platform.
 * - [ByIndex] — an OS interface index (1-based; `if_nametoindex` / `NetworkInterface.getIndex`).
 *
 * What goes out on an interface that is named goes around a VPN, if the device has one, so whoever names one says so with
 * [AroundVpn.Allowed]; without that word the interface is [Default]'s, the system's to pick:
 *
 * ```kotlin given="group: SocketAddress"
 * MulticastMembership.of(group).withNetworkInterface(MulticastInterface.ByName("en0", AroundVpn.Allowed))
 * ```
 */
sealed interface MulticastInterface {
    /** The kernel's default multicast interface (`INADDR_ANY` / ifindex 0). */
    data object Default : MulticastInterface

    /** By OS interface name (`"en0"`, `"eth0"`, `"lo"`/`"lo0"`). */
    @Value
    class ByName(
        val name: String,
        val around: AroundVpn.Allowed,
    ) : MulticastInterface

    /** By OS interface index (1-based). */
    @Value
    class ByIndex(
        val index: InterfaceIndex,
        val around: AroundVpn.Allowed,
    ) : MulticastInterface
}

/** The same platform capabilities with [DatagramCapability.Multicast] present: the one key a multicast channel differs on from
 * its unicast sibling. Every other key, [DatagramCapability.SendBuffers] included, is carried through. */
@ExperimentalDatagramApi
internal fun DatagramCapabilities.withMulticast(): DatagramCapabilities = with(DatagramCapability.Multicast, Support.Present)
