package com.ditchoom.udp

import com.ditchoom.address.IpFamily
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.HopLimitPreference
import com.ditchoom.transport.datagram.TellsWhenGone

/**
 * Node.js [MulticastDatagramChannel]. Data plane (`receive`/`send`/`close`/`localAddress`) delegates to a
 * plain [AnyPeerNodeDatagramChannel] over the same `dgram` socket (`by base` — addressed, so sending to
 * a group is an ordinary `send(groupAddress, payload)`); this class adds Node's first-class
 * multicast control (`addMembership` / `setMulticastTTL` / `setMulticastLoopback` /
 * `setMulticastInterface`).
 *
 * Node names an interface by a **string** of its own ([nodeInterfaceText]), not by OS name/index — so [MulticastInterface.ByName]
 * is looked up in `os.networkInterfaces()`, [MulticastInterface.Default] omits it (kernel
 * default), and [MulticastInterface.ByIndex] answers [MulticastRefused.Interface.NotSelectable] (Node has no v4
 * interface-index API). What Node throws from a control call is answered as a [MulticastRefused].
 */
@ExperimentalDatagramApi
internal class MulticastNodeDatagramChannel(
    private val socket: DgramSocket,
    private val base: AnyPeerNodeDatagramChannel,
    private val ipv6: Boolean,
) : MulticastDatagramChannel,
    AnyPeerDatagramChannel by base,
    TellsWhenGone by base {
    override val capabilities: DatagramCapabilities = base.capabilities.withMulticast()

    override suspend fun joinGroup(membership: MulticastMembership): Outcome<Unit, MulticastRefused> =
        membership(MulticastOperation.JoinGroup, membership) { group, on ->
            when (on) {
                NodeInterface.OfTheKernel -> socket.addMembership(group)
                is NodeInterface.Given -> socket.addMembership(group, on.text)
            }
        }

    override suspend fun leaveGroup(membership: MulticastMembership): Outcome<Unit, MulticastRefused> =
        membership(MulticastOperation.LeaveGroup, membership) { group, on ->
            when (on) {
                NodeInterface.OfTheKernel -> socket.dropMembership(group)
                is NodeInterface.Given -> socket.dropMembership(group, on.text)
            }
        }

    private fun membership(
        operation: MulticastOperation,
        membership: MulticastMembership,
        call: (group: String, on: NodeInterface) -> Unit,
    ): Outcome<Unit, MulticastRefused> {
        if (!base.isOpen) return Outcome.failed(MulticastRefused.ChannelClosed(operation))
        if (!membership.isGroupOf(if (ipv6) IpFamily.V6 else IpFamily.V4)) {
            return Outcome.failed(MulticastRefused.Membership.NotAGroup(membership))
        }
        return nodeInterface(membership.networkInterface).fold(
            { on ->
                try {
                    call(membership.group.ip.toString(), on)
                    Outcome.Ok
                } catch (t: Throwable) {
                    val code = nodeCodeOf(t)
                    Outcome.failed(nodeGroupRefusal(code, operation).of(membership, operation, code, PlatformDetail.of(t.message)))
                }
            },
            { Outcome.failed(it) },
        )
    }

    override suspend fun setHopLimit(hops: HopLimitPreference.Hops): Outcome<Unit, MulticastRefused> =
        option(MulticastOperation.SetHopLimit) { socket.setMulticastTTL(hops.value) }

    override suspend fun setLoopback(loopback: MulticastLoopback): Outcome<Unit, MulticastRefused> =
        option(MulticastOperation.SetLoopback) { socket.setMulticastLoopback(loopback == MulticastLoopback.Delivered) }

    override suspend fun setOutboundInterface(networkInterface: MulticastInterface): Outcome<Unit, MulticastRefused> {
        if (!base.isOpen) return Outcome.failed(MulticastRefused.ChannelClosed(MulticastOperation.SetOutboundInterface))
        return nodeInterface(networkInterface).fold(
            { on ->
                when (on) {
                    // Nothing to set: the kernel picks as long as nobody named one.
                    NodeInterface.OfTheKernel -> Outcome.Ok
                    is NodeInterface.Given ->
                        option(MulticastOperation.SetOutboundInterface) { socket.setMulticastInterface(on.text) }
                }
            },
            { Outcome.failed(it) },
        )
    }

    private inline fun option(
        operation: MulticastOperation,
        call: () -> Unit,
    ): Outcome<Unit, MulticastRefused> {
        if (!base.isOpen) return Outcome.failed(MulticastRefused.ChannelClosed(operation))
        return try {
            call()
            Outcome.Ok
        } catch (t: Throwable) {
            Outcome.failed(MulticastRefused.OptionFailed(operation, nodeCodeOf(t), PlatformDetail.of(t.message)))
        }
    }

    private fun nodeInterface(iface: MulticastInterface): Outcome<NodeInterface, MulticastRefused> =
        when (iface) {
            MulticastInterface.Default -> Outcome.ok(NodeInterface.OfTheKernel)
            is MulticastInterface.ByName -> {
                val text = nodeInterfaceText(iface.name, wantV6 = ipv6)
                if (text == null) Outcome.failed(MulticastRefused.Interface.NotFound(iface)) else Outcome.ok(NodeInterface.Given(text))
            }
            is MulticastInterface.ByIndex -> Outcome.failed(MulticastRefused.Interface.NotSelectable(iface))
        }
}

/** What Node is told of an interface. */
private sealed interface NodeInterface {
    /** Nothing: the kernel picks. */
    data object OfTheKernel : NodeInterface

    /** The [text] Node names one by ([nodeInterfaceText]). */
    class Given(
        val text: String,
    ) : NodeInterface
}

/** The `code` of an error Node gave, by its name. */
internal fun nodeCodeOf(error: dynamic): PlatformCode.Node {
    val code = error?.code
    return if (jsTypeOf(code) == "string") PlatformCode.Node.Code(code as String) else PlatformCode.Node.NoCode
}

/** Why Node took no join or no leave, by the name libuv gives the system's errno. */
private fun nodeGroupRefusal(
    code: PlatformCode.Node,
    operation: MulticastOperation,
): DatagramRefusal.Group =
    when (code) {
        PlatformCode.Node.NoCode -> DatagramRefusal.Group.Unnamed
        is PlatformCode.Node.Code ->
            when (code.name) {
                "ENODEV", "ENXIO", "ENETUNREACH", "EHOSTUNREACH" -> DatagramRefusal.Group.NoSuchInterface
                "EADDRINUSE" -> DatagramRefusal.Group.AlreadyJoined
                "EADDRNOTAVAIL" ->
                    if (operation ==
                        MulticastOperation.JoinGroup
                    ) {
                        DatagramRefusal.Group.NoSuchInterface
                    } else {
                        DatagramRefusal.Group.NotJoined
                    }
                "EINVAL", "EAFNOSUPPORT" -> DatagramRefusal.Group.NotAGroup
                "ENOBUFS", "ENOMEM" -> DatagramRefusal.Group.TooMany
                "EPERM", "EACCES" -> DatagramRefusal.Group.NotPermitted
                else -> DatagramRefusal.Group.Unnamed
            }
    }
