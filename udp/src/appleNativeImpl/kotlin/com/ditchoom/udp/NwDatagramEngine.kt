@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class, InternalSocketApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.InterfaceKind
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Zone
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.udp.nw.nw_udp_create
import com.ditchoom.udp.nw.nw_udp_create_dont_fragment
import com.ditchoom.udp.nw.nw_udp_create_dont_fragment_requiring
import com.ditchoom.udp.nw.nw_udp_create_from
import com.ditchoom.udp.nw.nw_udp_create_requiring
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import platform.Network.nw_connection_t

/**
 * The engine over Network.framework: one UDP `nw_connection_t` per [open], connected to one peer, as an [NwDatagramLink]. It keeps what
 * the direct Apple client has: the device's path awareness (Network.framework follows Wi-Fi and cellular moves of the interface it is
 * on), and it gives up what a descriptor would add: no chosen local port, no packet info, no ECN. The connection's path picks the address it
 * leaves from, unless the bind names one ([LinkBind.At]): then it leaves from that one alone, and follows no path to another. Where
 * Network.framework passes over the address it was given (a simulator's does, as it passes over a port), and the path's own is another, there
 * is no link ([DatagramRefusal.LinkRefusal.Broken.Unsupported]).
 *
 * A [NetworkPin.Kind] of Wi-Fi or cellular requires the connection to use an interface of that type, whichever the default route is
 * (the connection fails as not satisfiable when none is up, as [DatagramRefusal.LinkRefusal.NetworkGone]); any other binding is not pinnable.
 *
 * It says what it does not do when asked: an any-peer socket ([DatagramRefusal.LinkRefusal.Broken.Invalid]: that is [PosixDatagramEngine]'s), a
 * [NetworkBinding] other than the default route and a kind of interface ([DatagramRefusal.Pin.Unpinnable]), a chosen local port
 * ([DatagramRefusal.LinkRefusal.Broken.Unsupported]).
 *
 * [open] waits for the connection to settle, so it must not run on a loop, nor on a thread Network.framework's callbacks need (it never
 * does: they run on a queue of their own). [openWithoutWaiting] does not wait. Either gives up after [OPEN_BOUND_NANOS].
 */
internal class NwDatagramEngine(
    /** Asked whether this host holds an address: Network.framework does not say that it does not. */
    private val sockets: DatagramEngine,
) : DatagramEngine {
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
        val df = spec.fragmentation == Fragmentation.Forbidden
        val from = leavesFrom(spec.bind, peer)
        val connection =
            when (from) {
                is LeavesFrom.Refused -> return Connecting.Refused(from.refusal)
                is LeavesFrom.One ->
                    nw_udp_create_from(
                        hostOf(from.end),
                        host,
                        port,
                        df,
                        if (required is Required.Type) required.nwInterfaceType else ANY_INTERFACE,
                    )
                is LeavesFrom.ItsPaths -> along(required, host, port, df)
            } ?: return Connecting.Refused(DatagramRefusal.LinkRefusal.Broken.Io)
        return Connecting.Made(NwDatagramLink(connection, peer, spec.fragmentation, from))
    }

    /** Which address of this host [bind] has a connection to [peer] leave from: one no interface holds is refused, as a socket's bind refuses it. */
    private fun leavesFrom(
        bind: LinkBind,
        peer: PeerKey,
    ): LeavesFrom {
        val end = bind.address()
        if (bind !is LinkBind.At || end.hi == 0L && end.lo == 0L) return LeavesFrom.ItsPaths
        if (end.family != peer.family) return LeavesFrom.Refused(DatagramRefusal.Address.Unavailable)
        return when (val held = sockets.open(LinkSpec.of(bind, NetworkBinding.DefaultRoute))) {
            is Opened.Refused -> LeavesFrom.Refused(held.refusal)
            is Opened.Link ->
                when (val closed = held.link.close()) {
                    is LinkClosed.Closed -> LeavesFrom.One(end)
                    is LinkClosed.Failed -> LeavesFrom.Refused(closed.refusal.forOpen())
                }
        }
    }

    private fun along(
        required: Required,
        host: String,
        port: String,
        df: Boolean,
    ): nw_connection_t =
        when (required) {
            is Required.Default ->
                if (df) {
                    nw_udp_create_dont_fragment(host, port)
                } else {
                    nw_udp_create(host, port)
                }
            is Required.Type ->
                if (df) {
                    nw_udp_create_dont_fragment_requiring(host, port, required.nwInterfaceType)
                } else {
                    nw_udp_create_requiring(host, port, required.nwInterfaceType)
                }
            is Required.Unpinnable -> null
        }

    companion object {
        /** How long a connection may take to become ready or to be refused: a path that exists settles in milliseconds. */
        const val OPEN_BOUND_NANOS = 10_000_000_000L

        private const val ANY_INTERFACE = 0
    }
}

/** Which of this host's addresses a connection leaves from. */
internal sealed interface LeavesFrom {
    /** The one its path has, whichever that is. */
    data object ItsPaths : LeavesFrom

    /** [end]'s, whose port is the system's to choose. */
    class One(
        val end: PeerKey,
    ) : LeavesFrom

    class Refused(
        val refusal: DatagramRefusal.OpenRefusal,
    ) : LeavesFrom
}

/** Whether a connection that is ready and leaves from [local] is the one that was asked for. */
internal fun LeavesFrom.isMetBy(local: PeerKey): Boolean =
    when (this) {
        is LeavesFrom.ItsPaths -> true
        is LeavesFrom.One ->
            local.family == end.family && local.hi == end.hi && local.lo == end.lo && (end.scope == 0 || local.scope == end.scope)
        is LeavesFrom.Refused -> false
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
 * What [state] makes of this link's open: a ready one is armed and carries the address its path named, an ended one is let go, as is one that is
 * ready from another address than it was asked to leave from, and one whose path has named none yet is not open ([NwLinkState.Unlocated]).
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
            if (from.isMetBy(local)) {
                limitPayloadAt(local)
                arm()
                NwStanding.Done(Opened.Link(this, NwLinkPaths, LinkGroups.None, local, GrantedSocketBuffers.NotReported))
            } else {
                abandon()
                NwStanding.Done(Opened.Refused(DatagramRefusal.LinkRefusal.Broken.Unsupported))
            }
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

/** The text of [end]'s address, whatever its port, that Network.framework takes as a host. */
private fun hostOf(end: PeerKey): String =
    when (end.family) {
        PeerFamily.V4 -> IpAddress.V4(end.lo.toInt()).toString()
        PeerFamily.V6 ->
            IpAddress
                .V6(
                    end.hi,
                    end.lo,
                    if (end.scope ==
                        0
                    ) {
                        Zone.None
                    } else {
                        Zone.Index(InterfaceIndex(end.scope.toLong()))
                    },
                ).toString()
        PeerFamily.Unknown -> ""
    }

/** A connection has one path, which Network.framework moves itself: no re-opening on another network. */
internal object NwLinkPaths : LinkPaths {
    override fun reopen(): Reopened = Reopened.Refused(DatagramRefusal.LinkRefusal.Broken.Unsupported)
}
