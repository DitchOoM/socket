package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.quiche.core.loop.MAX_DATAGRAM
import com.ditchoom.quic.quiche.core.udp.InterfaceMtu
import com.ditchoom.quic.quiche.core.udp.InterfaceReach
import com.ditchoom.quic.quiche.core.udp.UDP_IPV4_HEADERS
import com.ditchoom.quic.quiche.core.udp.UDP_IPV6_HEADERS
import com.ditchoom.quic.quiche.core.udp.scanInterfaceMtus
import com.ditchoom.quic.quiche.isWildcard

/**
 * The largest UDP payload a path's outgoing interface carries: its MTU less the IP and UDP headers, at most
 * [MAX_DATAGRAM]. It bounds what a connection advertises it receives and how far its path MTU discovery probes; the
 * path itself may carry less, which the probes find out.
 */
internal sealed interface PathCeiling {
    /** No interface answered for the path: the endpoint sizes its datagrams by its options alone. */
    data object Unknown : PathCeiling

    class Known(
        val payload: Int,
    ) : PathCeiling
}

/** The ceiling of an interface with [mtu] for datagrams of [family]; an MTU no payload fits is [PathCeiling.Unknown]. */
internal fun ceilingOf(
    mtu: Int,
    family: PeerFamily,
): PathCeiling {
    val payload = mtu - if (family == PeerFamily.V6) UDP_IPV6_HEADERS else UDP_IPV4_HEADERS
    return if (payload <= 0) PathCeiling.Unknown else PathCeiling.Known(minOf(payload, MAX_DATAGRAM))
}

/**
 * The host's interface MTUs, read on the first ask and again when an address is asked for that the last read did not
 * have: an interface that came up since. Confined to the setup lane, which every connect and serve runs on.
 */
@Confined
internal class HostMtus(
    private val scan: () -> List<InterfaceMtu> = ::scanInterfaceMtus,
) {
    private var table: Table = Table.Unread

    /**
     * The ceiling of the interface [local] is an address of. A wildcard [local] serves peers beyond the host: the largest
     * of its family's interfaces that leave it, or loopback's on a host with none.
     */
    fun ceilingOf(local: PeerKey): PathCeiling {
        val key = local.hostAlone()
        if (key.isWildcard()) {
            return when (val leaving = largest(key.family, InterfaceReach.LeavesHost)) {
                is PathCeiling.Known -> leaving
                is PathCeiling.Unknown -> largest(key.family, InterfaceReach.Loopback)
            }
        }
        return when (val first = find(key)) {
            is PathCeiling.Known -> first
            is PathCeiling.Unknown -> {
                rescan()
                find(key)
            }
        }
    }

    /** A client's ceiling once its socket is open: its [local] address's interface's, or the estimate for [peer] if unbound. */
    fun clientCeiling(
        local: PeerKey,
        peer: PeerKey,
    ): PathCeiling = if (local.hostAlone().isWildcard()) estimateFor(peer) else ceilingOf(local)

    /**
     * Before a client's socket is open, the most its path to [peer] may carry: the loopback interface's ceiling for a
     * loopback peer, else the largest of the interfaces of [peer]'s family that leave the host.
     */
    fun estimateFor(peer: PeerKey): PathCeiling {
        val key = peer.hostAlone()
        return largest(key.family, if (key.isLoopback()) InterfaceReach.Loopback else InterfaceReach.LeavesHost)
    }

    private fun find(key: PeerKey): PathCeiling =
        interfaces()
            .filter { it.address.family == key.family && it.address.hi == key.hi && it.address.lo == key.lo }
            .maxOfOrNull { it.mtu }
            .let { mtu -> if (mtu == null) PathCeiling.Unknown else ceilingOf(mtu, key.family) }

    private fun largest(
        family: PeerFamily,
        reach: InterfaceReach,
    ): PathCeiling {
        val mtu =
            interfaces()
                .filter { it.address.family == family && it.reach == reach }
                .maxOfOrNull { it.mtu }
        return if (mtu == null) PathCeiling.Unknown else ceilingOf(mtu, family)
    }

    private fun interfaces(): List<InterfaceMtu> =
        when (val read = table) {
            is Table.Read -> read.interfaces
            Table.Unread -> rescan()
        }

    private fun rescan(): List<InterfaceMtu> = scan().also { table = Table.Read(it) }

    /** The interface table, before and after its first read. */
    private sealed interface Table {
        data object Unread : Table

        class Read(
            val interfaces: List<InterfaceMtu>,
        ) : Table
    }
}

/** The address alone: no port, no scope. */
internal fun PeerKey.hostAlone(): PeerKey =
    when (family) {
        PeerFamily.V4 -> PeerKey.v4(0, lo)
        PeerFamily.V6 -> PeerKey.v6(0, hi, lo)
        PeerFamily.Unknown -> this
    }

/** Whether this address, [hostAlone], is one of the host's own loopback. */
internal fun PeerKey.isLoopback(): Boolean =
    when (family) {
        PeerFamily.V4 -> (lo ushr 24) == 127L
        PeerFamily.V6 -> hi == 0L && lo == 1L
        PeerFamily.Unknown -> false
    }
