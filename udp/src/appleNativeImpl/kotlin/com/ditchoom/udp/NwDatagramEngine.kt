@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class, InternalSocketApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.address.InterfaceKind
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerAddress
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.endpoint
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.udp.nw.nw_udp_create
import com.ditchoom.udp.nw.nw_udp_create_dont_fragment
import com.ditchoom.udp.nw.nw_udp_create_dont_fragment_requiring
import com.ditchoom.udp.nw.nw_udp_create_requiring
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get

/**
 * The engine over Network.framework: one UDP `nw_connection_t` per [open], connected to one peer, as an [NwDatagramLink]. It keeps what
 * the direct Apple client has: the device's path awareness (Network.framework follows Wi-Fi and cellular moves of the interface it is
 * on), and it gives up what a descriptor would add: no chosen local port or address (the connection's path picks both), no packet info,
 * no ECN. A [NetworkPin.Kind] of Wi-Fi or cellular requires the connection to use an interface of that type, whichever the default route is
 * (the connection fails as not satisfiable when none is up, as [DatagramRefusal.LinkRefusal.NetworkGone]); any other binding is not pinnable.
 *
 * It says what it does not do when asked: an any-peer socket ([DatagramRefusal.LinkRefusal.Broken.Invalid]: that is [PosixDatagramEngine]'s), a
 * [NetworkBinding] other than the default route and a kind of interface ([DatagramRefusal.Pin.Unpinnable]), a chosen local port
 * ([DatagramRefusal.LinkRefusal.Broken.Unsupported]).
 *
 * [open] waits for the connection to settle, so it must not run on a loop, nor on a thread Network.framework's callbacks need (it never
 * does: they run on a queue of their own). [openWithoutWaiting] does not wait. Either gives up after [OPEN_BOUND_NANOS].
 */
internal class NwDatagramEngine : DatagramEngine {
    override fun open(spec: LinkSpec): Opened =
        when (val made = connect(spec)) {
            is Connecting.Refused -> Opened.Refused(made.refusal)
            is Connecting.Made -> {
                when (val now = made.link.standingAt(made.link.start(OPEN_BOUND_NANOS))) {
                    is NwStanding.Done -> now.opened
                    // Not settled in time: a path that never came, or one that was ready and never named an address.
                    is NwStanding.Starting -> {
                        val ended = made.link.now().endedAtBound()
                        made.link.abandon()
                        Opened.Refused(ended.refusal.forOpen())
                    }
                }
            }
        }.told(spec)

    override fun openWithoutWaiting(spec: LinkSpec): Opening =
        when (val made = connect(spec)) {
            is Connecting.Refused -> Opening.Settled(Opened.Refused(made.refusal).told(spec))
            is Connecting.Made -> {
                made.link.startWithin(OPEN_BOUND_NANOS)
                Opening.Arriving(NwLinkInTheMaking(made.link, spec))
            }
        }

    /** The connection [spec] describes, not started, or why there is none. */
    private fun connect(spec: LinkSpec): Connecting {
        val required = requiredOf(spec.binding)
        if (required is Required.Unpinnable) return Connecting.Refused(DatagramRefusal.Pin.Unpinnable)
        if (spec.bind is LinkBind.Group || spec.bind.address().port != 0) {
            return Connecting.Refused(DatagramRefusal.LinkRefusal.Broken.Unsupported)
        }
        val peering = spec.peering
        if (peering !is Peering.OnePeer) return Connecting.Refused(DatagramRefusal.LinkRefusal.Broken.Invalid)
        val peer = peering.peer
        if (peer.family == PeerFamily.Unknown || peer.port == 0) return Connecting.Refused(DatagramRefusal.Address.Unavailable)
        val host = hostOf(peer)
        val port = peer.port.toString()
        val connection =
            when (required) {
                is Required.Default ->
                    if (spec.fragmentation ==
                        Fragmentation.Forbidden
                    ) {
                        nw_udp_create_dont_fragment(host, port)
                    } else {
                        nw_udp_create(host, port)
                    }
                is Required.Type ->
                    if (spec.fragmentation == Fragmentation.Forbidden) {
                        nw_udp_create_dont_fragment_requiring(host, port, required.nwInterfaceType)
                    } else {
                        nw_udp_create_requiring(host, port, required.nwInterfaceType)
                    }
                is Required.Unpinnable -> null
            } ?: return Connecting.Refused(DatagramRefusal.LinkRefusal.Broken.Io)
        return Connecting.Made(NwDatagramLink(connection, peer, spec.fragmentation))
    }

    companion object {
        /** How long a connection may take to become ready or to be refused: a path that exists settles in milliseconds. */
        const val OPEN_BOUND_NANOS = 10_000_000_000L
    }
}

/** A connection of one peer, or why none was made. */
private sealed interface Connecting {
    class Refused(
        val refusal: DatagramRefusal.OpenRefusal,
    ) : Connecting

    class Made(
        val link: NwDatagramLink,
    ) : Connecting
}

/** A connection that was started and nobody waits for; its state handler wakes the loop. */
private class NwLinkInTheMaking(
    private val link: NwDatagramLink,
    private val spec: LinkSpec,
) : LinkInTheMaking {
    private val arriving = Opening.Arriving(this)

    override val waits: LinkWaits get() = link.waits

    override fun settle(): Opening {
        link.locate()
        return when (val now = link.standingAt(link.now())) {
            is NwStanding.Done -> Opening.Settled(now.opened.told(spec))
            is NwStanding.Starting -> arriving
        }
    }

    override fun abandon() = link.abandon()
}

/** What a started connection's state makes of its open. */
internal sealed interface NwStanding {
    data object Starting : NwStanding

    class Done(
        val opened: Opened,
    ) : NwStanding
}

/**
 * What [state] makes of this link's open: a ready one is armed and carries the address its path named, an ended one is let go, and one whose
 * path has named none yet is not open ([NwLinkState.Unlocated]).
 */
internal fun NwDatagramLink.standingAt(state: NwLinkState): NwStanding =
    when (state) {
        is NwLinkState.Starting, is NwLinkState.Unlocated -> NwStanding.Starting
        is NwLinkState.Ended -> {
            abandon()
            NwStanding.Done(Opened.Refused(state.refusal.forOpen()))
        }
        is NwLinkState.Ready -> {
            val local = localAddress()
            limitPayloadAt(local)
            arm()
            NwStanding.Done(Opened.Link(this, NwLinkPaths, LinkGroups.None, local, GrantedSocketBuffers.NotReported))
        }
    }

/** The interface a connection is required to use for a binding. */
internal sealed interface Required {
    /** No requirement: the default route. */
    data object Default : Required

    /** An interface of [nwInterfaceType] (`nw_interface_type_t`). */
    class Type(
        val nwInterfaceType: Int,
    ) : Required

    data object Unpinnable : Required
}

internal fun requiredOf(binding: NetworkBinding): Required =
    when (binding) {
        is NetworkBinding.DefaultRoute -> Required.Default
        is NetworkBinding.To -> requiredOf(binding.pin)
    }

private fun requiredOf(pin: NetworkPin): Required =
    when (pin) {
        is NetworkPin.Kind ->
            when (pin.kind) {
                InterfaceKind.Wifi -> Required.Type(NwRequiredInterface.Wifi.nwInterfaceType)
                InterfaceKind.Cellular -> Required.Type(NwRequiredInterface.Cellular.nwInterfaceType)
                InterfaceKind.Wired -> Required.Type(NwRequiredInterface.Wired.nwInterfaceType)
            }
        is NetworkPin.Interface, is NetworkPin.Handle -> Required.Unpinnable
    }

/** The text of [peer]'s address that Network.framework takes as a host. */
private fun hostOf(peer: PeerKey): String =
    when (val endpoint = peer.endpoint()) {
        is PeerAddress.Endpoint -> endpoint.address.ip.toString()
        PeerAddress.NoEndpoint -> ""
    }

/** A connection has one path, which Network.framework moves itself: no re-opening on another network. */
internal object NwLinkPaths : LinkPaths {
    override fun reopen(): Reopened = Reopened.Refused(DatagramRefusal.LinkRefusal.Broken.Unsupported)
}
