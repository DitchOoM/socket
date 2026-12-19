@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class, InternalSocketApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.udp.nw.nw_udp_create
import com.ditchoom.udp.nw.nw_udp_create_dont_fragment
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get

/**
 * The engine over Network.framework: one UDP `nw_connection_t` per [open], connected to one peer, as an [NwDatagramLink]. It keeps what
 * the direct Apple client has: the device's path awareness (Network.framework follows Wi-Fi and cellular moves of the interface it is
 * on), and it gives up what a descriptor would add: no chosen local port or address (the connection's path picks both), no packet info,
 * no ECN, no pinning to a network.
 *
 * It says what it does not do when asked: an any-peer socket ([DatagramRefusal.Invalid]: that is [PosixDatagramEngine]'s), a
 * [NetworkBinding] other than the default route ([DatagramRefusal.Pin.Unpinnable]), [PortShare.BesideWildcard] and a chosen local port
 * ([DatagramRefusal.Unsupported]).
 *
 * [open] waits for the connection to settle, so it must not run on a thread Network.framework's callbacks need (it never does: they
 * run on a queue of their own), and it gives up after [OPEN_BOUND_NANOS].
 */
internal class NwDatagramEngine : DatagramEngine {
    override fun open(spec: LinkSpec): Opened = connect(spec).told(spec)

    private fun connect(spec: LinkSpec): Opened {
        if (spec.binding != NetworkBinding.DefaultRoute) return Opened.Refused(DatagramRefusal.Pin.Unpinnable)
        if (spec.share != PortShare.Alone || spec.local.port != 0) return Opened.Refused(DatagramRefusal.Unsupported)
        val peering = spec.peering
        if (peering !is Peering.Connected) return Opened.Refused(DatagramRefusal.Invalid)
        val peer = peering.peer
        if (peer.family == PeerFamily.Unknown || peer.port == 0) return Opened.Refused(DatagramRefusal.Address.Unavailable)
        val host = hostOf(peer)
        val port = peer.port.toString()
        val connection =
            (if (spec.fragmentation == Fragmentation.Never) nw_udp_create_dont_fragment(host, port) else nw_udp_create(host, port))
                ?: return Opened.Refused(DatagramRefusal.Io)
        val link = NwDatagramLink(connection, peer)
        when (val settled = link.start(OPEN_BOUND_NANOS)) {
            is NwLinkState.Ready -> Unit
            is NwLinkState.Ended -> {
                link.abandon()
                return Opened.Refused(settled.refusal)
            }
            // Not settled in time: a path that never came.
            is NwLinkState.Starting -> {
                link.abandon()
                return Opened.Refused(DatagramRefusal.NoRoute.Network)
            }
        }
        val local = localOf(link, peer.family)
        link.limitPayloadAt(local)
        link.arm()
        return Opened.Link(link, NwLinkPaths, local, GrantedSocketBuffers.NotReported)
    }

    private fun localOf(
        link: NwDatagramLink,
        family: PeerFamily,
    ): PeerKey {
        val known = link.localAddress()
        if (known.family != PeerFamily.Unknown) return known
        // The path has not said yet: the wildcard of the peer's family, as the direct client reports it.
        return if (family == PeerFamily.V6) PeerKey.v6(0, 0L, 0L) else PeerKey.v4(0, 0L)
    }

    companion object {
        /** How long a connection may take to become ready or to be refused: a path that exists settles in milliseconds. */
        const val OPEN_BOUND_NANOS = 10_000_000_000L
    }
}

/** The text of [peer]'s address that Network.framework takes as a host. */
private fun hostOf(peer: PeerKey): String = if (peer.family == PeerFamily.V6) formatIpv6(peer.hi, peer.lo) else formatIpv4(peer.lo)

/** A connection has one path, which Network.framework moves itself: no second socket beside it, and no re-opening on another network. */
internal object NwLinkPaths : LinkPaths {
    override fun openBeside(
        local: PeerKey,
        binding: NetworkBinding,
    ): Beside = Beside.Unsupported

    override fun settleBeside(): Beside = Beside.Unsupported

    override fun promote() = Unit

    override fun reopen(): Reopened = Reopened.Refused(DatagramRefusal.Unsupported)

    override fun closeSecond() = Unit
}
