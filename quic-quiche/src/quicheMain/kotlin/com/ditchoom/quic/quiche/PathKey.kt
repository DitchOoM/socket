package com.ditchoom.quic.quiche

import com.ditchoom.address.IpFamily
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.trace.TracePath
import com.ditchoom.udp.SockAddrLayout
import com.ditchoom.udp.SockAddrWire

/**
 * Allocation-free identity for a network path's local or peer address, used by the
 * multi-socket migration driver (slice 3) to route each outgoing datagram to the
 * socket bound to a given local address and to match path-event addresses.
 *
 * [hi]/[lo] hold the raw address bits (IPv4 packs into [lo] with [hi] == 0; IPv6
 * fills both). Byte order is unspecified on purpose — a [PathKey] is only ever
 * compared, never reconstructed into an address — so two decodes of the same
 * sockaddr are equal and two distinct addresses differ. No `ByteArray` (the
 * production no-ByteArray rule); a value-based [data class] gives correct equality
 * for use as a `Map` key.
 */
internal data class PathKey(
    /** 4 (IPv4), 6 (IPv6), or 0 (unknown). */
    val family: Int,
    val port: Int,
    val hi: Long,
    val lo: Long,
)

/**
 * This path as a trace records it, or null for a path of no address (family 0): a trace names a path only when it has one.
 * The trace model is neutral of this module, so the projection is made here, where [PathKey] is known.
 */
internal fun PathKey.toTracePath(): TracePath? =
    when (family) {
        4 -> TracePath(IpFamily.V4, port, hi, lo)
        6 -> TracePath(IpFamily.V6, port, hi, lo)
        else -> null
    }

/**
 * Decode the sockaddr at native pointer [addr] into an allocation-free [PathKey].
 * Both sides of a routing comparison decode through the same [QuicheApi] backend,
 * so equality is consistent regardless of the unspecified byte order in [PathKey].
 */
internal fun QuicheApi.decodePathKey(addr: Long): PathKey =
    when (sockAddrFamily(addr)) {
        4 -> PathKey(family = 4, port = sockAddrPort(addr), hi = 0L, lo = sockAddrV4(addr))
        6 -> PathKey(family = 6, port = sockAddrPort(addr), hi = sockAddrV6Hi(addr), lo = sockAddrV6Lo(addr))
        else -> PathKey(family = 0, port = 0, hi = 0L, lo = 0L)
    }

/**
 * The [PathKey] of the sockaddr whose bytes [u8] reads (offset to byte, low 8 bits), in [layout]: the one reader for
 * every source of sockaddr bytes that is not quiche's own struct (a buffer, a Network.framework copy). Inline, so a
 * lambda literal costs no object.
 */
@OptIn(ExperimentalDatagramApi::class)
internal inline fun pathKeyOf(
    layout: SockAddrLayout,
    u8: (Int) -> Int,
): PathKey =
    when (SockAddrWire.familyOf(layout, u8)) {
        4 -> PathKey(family = 4, port = SockAddrWire.port(u8), hi = 0L, lo = SockAddrWire.v4(u8))
        6 ->
            PathKey(
                family = 6,
                port = SockAddrWire.port(u8),
                hi = SockAddrWire.v6Hi(u8),
                lo = SockAddrWire.v6Lo(u8),
            )
        else -> PathKey(family = 0, port = 0, hi = 0L, lo = 0L)
    }
