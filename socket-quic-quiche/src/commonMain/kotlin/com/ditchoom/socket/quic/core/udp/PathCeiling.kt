package com.ditchoom.socket.quic.core.udp

import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.core.loop.MAX_DATAGRAM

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

/** The headers ahead of a UDP payload: 20 bytes of IPv4 or 40 of IPv6, and 8 of UDP. */
internal const val UDP_IPV4_HEADERS = 28
internal const val UDP_IPV6_HEADERS = 48

/** The ceiling of an interface with [mtu] for datagrams of [family] (4 or 6); an MTU no payload fits is [PathCeiling.Unknown]. */
internal fun ceilingOf(
    mtu: Int,
    family: Int,
): PathCeiling {
    val payload = mtu - if (family == 6) UDP_IPV6_HEADERS else UDP_IPV4_HEADERS
    return if (payload <= 0) PathCeiling.Unknown else PathCeiling.Known(minOf(payload, MAX_DATAGRAM))
}

/** One address of an interface that is up, with the interface's MTU. [address]'s port is 0. */
internal class InterfaceMtu(
    val address: PathKey,
    val mtu: Int,
    val loopback: Boolean,
)

/** The addresses of the host's interfaces that are up, each with its interface's MTU; none where the table cannot be read. */
internal expect fun scanInterfaceMtus(): List<InterfaceMtu>

/**
 * The host's interface MTUs, read on the first ask and again when an address is asked for that the last read did not
 * have: an interface that came up since. Confined to the setup lane, which every connect and serve runs on.
 */
internal class HostMtus(
    private val scan: () -> List<InterfaceMtu> = ::scanInterfaceMtus,
) {
    private var read: List<InterfaceMtu> = emptyList()
    private var scanned = false

    /**
     * The ceiling of the interface [local] is an address of. A wildcard [local] serves peers beyond the host: the largest
     * of its family's interfaces that leave it, or loopback's on a host with none.
     */
    fun ceilingOf(local: PathKey): PathCeiling {
        val key = local.unmapped()
        if (key.isWildcard()) {
            return when (val leaving = largest(key.family, Reach.LeavesHost)) {
                is PathCeiling.Known -> leaving
                is PathCeiling.Unknown -> largest(key.family, Reach.Loopback)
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
        local: PathKey,
        peer: PathKey,
    ): PathCeiling = if (local.unmapped().isWildcard()) estimateFor(peer) else ceilingOf(local)

    /**
     * Before a client's socket is open, the most its path to [peer] may carry: the loopback interface's ceiling for a
     * loopback peer, else the largest of the interfaces of [peer]'s family that leave the host.
     */
    fun estimateFor(peer: PathKey): PathCeiling {
        val key = peer.unmapped()
        return largest(key.family, if (key.isLoopback()) Reach.Loopback else Reach.LeavesHost)
    }

    private fun find(key: PathKey): PathCeiling =
        interfaces()
            .filter { it.address.family == key.family && it.address.hi == key.hi && it.address.lo == key.lo }
            .maxOfOrNull { it.mtu }
            .let { mtu -> if (mtu == null) PathCeiling.Unknown else ceilingOf(mtu, key.family) }

    private fun largest(
        family: Int,
        reach: Reach,
    ): PathCeiling {
        val mtu =
            interfaces()
                .filter { it.address.family == family && reach.takes(it.loopback) }
                .maxOfOrNull { it.mtu }
        return if (mtu == null) PathCeiling.Unknown else ceilingOf(mtu, family)
    }

    private fun interfaces(): List<InterfaceMtu> {
        if (!scanned) rescan()
        return read
    }

    private fun rescan() {
        read = scan()
        scanned = true
    }

    /** Which interfaces a ceiling is the largest of. */
    private enum class Reach {
        Loopback,
        LeavesHost,
        ;

        fun takes(loopback: Boolean): Boolean =
            when (this) {
                Loopback -> loopback
                LeavesHost -> !loopback
            }
    }
}

/** An IPv4-mapped IPv6 address as the IPv4 address it maps; any other as it is, without its port. */
private fun PathKey.unmapped(): PathKey =
    if (family == 6 && hi == 0L && (lo ushr 32) == V4_MAPPED) {
        PathKey(4, 0, 0L, lo and V4_MASK)
    } else {
        PathKey(family, 0, hi, lo)
    }

private fun PathKey.isWildcard(): Boolean = hi == 0L && lo == 0L

private fun PathKey.isLoopback(): Boolean =
    when (family) {
        4 -> (lo ushr 24) == 127L
        else -> hi == 0L && lo == 1L
    }

private const val V4_MAPPED = 0xFFFFL
private const val V4_MASK = 0xFFFF_FFFFL
