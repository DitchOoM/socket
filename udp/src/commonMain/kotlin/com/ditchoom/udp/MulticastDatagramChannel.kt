package com.ditchoom.udp

import com.ditchoom.address.SocketAddress
import com.ditchoom.outcome.Value
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.PlatformDetail

/**
 * A UDP [AnyPeerDatagramChannel] that additionally exposes IP **multicast** group control (RFC 1112 /
 * RFC 2710 any-source multicast). Produced only by [UdpSocket.bindMulticast] — a plain [UdpSocket.bind]
 * channel is a bare [AnyPeerDatagramChannel] with no membership surface, so a socket that was never
 * opened for multicast can never be asked to join a group (no impossible states). Its [capabilities]
 * report [DatagramCapabilities.multicast] == `true`.
 *
 * The data plane (`receive`/`send`/`close`) is exactly an [AnyPeerDatagramChannel]'s: a received
 * multicast [com.ditchoom.udp.Datagram] carries the *sender's* unicast address as its `peer`, and
 * sending to a group is an ordinary `send(groupAddress, payload)`. This interface adds only the
 * socket-lifetime control plane that unicast UDP lacks:
 *
 * - [joinGroup] / [leaveGroup] — start / stop receiving a group's datagrams on an interface.
 * - [setTimeToLive] — bound how many hops *outbound* multicast may travel (`IP_MULTICAST_TTL` /
 *   `IPV6_MULTICAST_HOPS`).
 * - [setLoopback] — whether datagrams this socket sends to a group it has joined are also delivered
 *   back to this host (`IP_MULTICAST_LOOP`; on by default, which is what same-host tests rely on).
 * - [setOutboundInterface] — which interface *outbound* multicast egresses (`IP_MULTICAST_IF`).
 *
 * Source-specific multicast (SSM, RFC 4607) is not offered; every join is any-source.
 *
 * Threading matches [AnyPeerDatagramChannel]: confine `receive` and `send` each to one coroutine. The
 * control operations are `suspend` so a platform that must hop to a socket-owning dispatcher (Apple) can,
 * but they are cheap `setsockopt`-class calls, not blocking I/O. Every control operation throws
 * [MulticastException] on failure — never a bare platform error string.
 *
 * A control operation on a closed channel — including one racing the [close] that closes it — never reaches
 * the socket: it is refused with [MulticastException.ChannelClosed]. That is a correctness property, not a
 * convenience. A backend whose control plane names a raw descriptor would otherwise `setsockopt` a
 * descriptor number the OS has already handed to an unrelated socket.
 */
@ExperimentalDatagramApi
@SubclassOptInRequired(InternalSocketApi::class)
interface MulticastDatagramChannel : AnyPeerDatagramChannel {
    /**
     * Begin receiving datagrams sent to [membership]'s group on its interface (`IP_ADD_MEMBERSHIP` /
     * `IPV6_JOIN_GROUP`). Joining a group already joined on the same interface is a no-op-or-error at the
     * OS layer surfaced as [MulticastException]; join distinct interfaces for the same group with distinct
     * [MulticastMembership]s.
     */
    suspend fun joinGroup(membership: MulticastMembership)

    /** Stop receiving [membership]'s group on its interface (`IP_DROP_MEMBERSHIP` / `IPV6_LEAVE_GROUP`). */
    suspend fun leaveGroup(membership: MulticastMembership)

    /**
     * Set the outbound multicast hop limit to [hops] (`IP_MULTICAST_TTL` / `IPV6_MULTICAST_HOPS`), `0..255` (range-checked
     * when the [HopLimitPreference.Hops] is built, so an out-of-range value never reaches here).
     * `1` (the kernel default) confines traffic to the local subnet; `0` prevents egress past this host.
     */
    suspend fun setTimeToLive(hops: HopLimitPreference.Hops)

    /**
     * Choose whether this socket's own outbound multicast loops back to the host (`IP_MULTICAST_LOOP`).
     * Default is [MulticastLoopback.Delivered] — required for a sender and a receiver on the *same* host (the same-host test
     * shape) to see each other's group datagrams.
     */
    suspend fun setLoopback(loopback: MulticastLoopback)

    /** Select which interface outbound multicast egresses (`IP_MULTICAST_IF`). */
    suspend fun setOutboundInterface(networkInterface: MulticastInterface)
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
 * it on. The [group]'s [SocketAddress.host] and [SocketAddress.family] name the group (its port is ignored
 * — the receiving port is fixed by [UdpSocket.bindMulticast]); resolve it via [UdpSocket.resolve].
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
 */
sealed interface MulticastInterface {
    /** The kernel's default multicast interface (`INADDR_ANY` / ifindex 0). */
    data object Default : MulticastInterface

    /** By OS interface name (`"en0"`, `"eth0"`, `"lo"`/`"lo0"`). */
    @Value
    class ByName(
        val name: String,
    ) : MulticastInterface

    /** By OS interface index (1-based). */
    @Value
    class ByIndex(
        val index: Int,
    ) : MulticastInterface
}

/**
 * A multicast control-plane operation failed. A **sealed** hierarchy so a consumer branches on the *kind*
 * of failure (a `when` over the subtypes) instead of parsing [message] strings — the typed seam the
 * `errors-stay-typed-never-strings` directive requires. Each subtype carries the structured context of the
 * failure (the group, the interface, the OS [cause]); [message] stays human-readable for logs.
 *
 * Note: a caller precondition violation — an out-of-range TTL passed to [MulticastDatagramChannel.setTimeToLive]
 * — is an [IllegalArgumentException], not a [MulticastException]: it is a programming error caught at the
 * boundary, not a runtime network/OS condition a consumer would branch on.
 */
@ExperimentalDatagramApi
sealed class MulticastException(
    cause: Throwable? = null,
) : RuntimeException("", cause) {
    /** Derived from the typed facts each subtype holds, on demand. */
    abstract override val message: String

    /** The named / indexed [networkInterface] does not exist on this host. */
    class NoSuchInterface(
        val networkInterface: MulticastInterface,
        cause: Throwable? = null,
    ) : MulticastException(cause) {
        override val message: String get() = "no such network interface: $networkInterface"
    }

    /** This platform cannot select an interface the requested way (e.g. [MulticastInterface.ByIndex] on
     * Node, which names interfaces only by address). */
    class UnsupportedInterface(
        val networkInterface: MulticastInterface,
    ) : MulticastException() {
        override val message: String get() = "unsupported interface selector $networkInterface"
    }

    /** Joining [group] on [networkInterface] failed, as [fault] says (no route, permission, bad address, already joined). */
    class JoinFailed(
        val group: SocketAddress,
        val networkInterface: MulticastInterface,
        val fault: MulticastFault,
        cause: Throwable? = null,
    ) : MulticastException(cause) {
        override val message: String get() = "joinGroup ${group.ip} on $networkInterface failed: ${fault.describe()}"
    }

    /** Leaving [group] on [networkInterface] failed, as [fault] says, including leaving a group that was never joined. */
    class LeaveFailed(
        val group: SocketAddress,
        val networkInterface: MulticastInterface,
        val fault: MulticastFault,
        cause: Throwable? = null,
    ) : MulticastException(cause) {
        override val message: String get() = "leaveGroup ${group.ip} on $networkInterface failed: ${fault.describe()}"
    }

    /** Setting a multicast socket option ([operation]: TTL / loopback / outbound interface) failed at the OS layer, as [detail] says. */
    class OptionFailed(
        val operation: MulticastOperation,
        val detail: PlatformDetail,
        cause: Throwable? = null,
    ) : MulticastException(cause) {
        override val message: String get() = "${operation.label} failed" + detail.suffix()
    }

    /**
     * [operation] never reached the socket: the channel was closed before this call was admitted to the
     * descriptor. Its own subtype rather than a [JoinFailed]/[OptionFailed] carrying the word "closed" in a
     * detail string, because the two are different facts and a consumer branches on the difference: an
     * [OptionFailed] means the kernel rejected the option on *this* channel's socket and a retry is
     * pointless in the same way twice, while this one means the channel is gone — reopen, do not retry.
     *
     * Load-bearing, not cosmetic: a backend whose control plane names a raw descriptor must decide
     * "closed" in the same atomic step that admits the call, or the `setsockopt` lands on whatever socket
     * the process has since been handed that descriptor number. Reporting a distinct type is what lets a
     * test tell "refused before the syscall" apart from "the syscall failed", which is the only way to see
     * that difference from the caller's side. The Apple and Linux backends report it. The JVM and Node
     * backends delegate the closed check to their runtime's own channel
     * (`ClosedChannelException` / a Node throw), which surfaces through [JoinFailed]/[OptionFailed] — no
     * descriptor of theirs is reachable after close, so there is nothing to steal there.
     */
    class ChannelClosed(
        val operation: MulticastOperation,
    ) : MulticastException() {
        override val message: String get() = "${operation.label} refused: the channel is closed"
    }
}

/** A multicast control-plane operation: the one a [MulticastException] says failed. */
@ExperimentalDatagramApi
enum class MulticastOperation(
    internal val label: String,
) {
    JoinGroup("joinGroup"),
    LeaveGroup("leaveGroup"),
    SetTimeToLive("setTimeToLive"),
    SetLoopback("setLoopback"),
    SetOutboundInterface("setOutboundInterface"),
}

/** Why a membership change failed. */
@ExperimentalDatagramApi
sealed interface MulticastFault {
    /** Human-readable rendering, built lazily by the exception's message. */
    fun describe(): String

    /** The OS rejected the change and said [detail]. */
    @Value
    class Rejected(
        val detail: PlatformDetail,
    ) : MulticastFault {
        override fun describe() = detail.textOr("rejected by the OS")
    }

    /** The group is already joined on that interface. */
    data object AlreadyJoined : MulticastFault {
        override fun describe() = "already joined"
    }

    /** The group was never joined on that interface. */
    data object NotJoined : MulticastFault {
        override fun describe() = "not joined"
    }

    /** The channel was closed. */
    data object ChannelGone : MulticastFault {
        override fun describe() = "channel closed"
    }
}

/** The same platform capabilities with [DatagramCapability.Multicast] present: the one key a multicast channel differs on from
 * its unicast sibling. Every other key, [DatagramCapability.SendBuffers] included, is carried through. */
@ExperimentalDatagramApi
internal fun DatagramCapabilities.withMulticast(): DatagramCapabilities = with(DatagramCapability.Multicast, Support.Present)
