package com.ditchoom.quic.quiche

import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Stack
import com.ditchoom.address.Zone
import com.ditchoom.trace.TracePath
import com.ditchoom.transport.ExperimentalDatagramApi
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
    /**
     * The interface index of a link-local IPv6 address (`sin6_scope_id`), 0 for none: without it the system cannot tell which link the
     * address is on, and a send to it is refused. It is the sockets' alone: quiche is told none, so an address it writes has none.
     */
    val scope: Int = 0,
)

/**
 * Whether this and [other] name one end: the same address and port, on the same interface where both name one. An address given with no
 * zone (a candidate from the peer's text) is the one a datagram came from on whatever link it did.
 */
internal fun PathKey.isSameEnd(other: PathKey): Boolean =
    port == other.port &&
        hi == other.hi &&
        lo == other.lo &&
        family == other.family &&
        (scope == other.scope || scope == 0 || other.scope == 0)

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

/** The key of this address on [port], which may be 0 for a socket the system gives a port: a bind request, never a sent-to address. */
internal fun IpAddress.pathKeyAt(port: Int): PathKey =
    when (this) {
        is IpAddress.V4 -> PathKey(family = 4, port = port, hi = 0L, lo = bits.toLong() and IPV4_BITS)
        is IpAddress.V6 -> PathKey(family = 6, port = port, hi = hi, lo = lo, scope = zone.scope())
    }

/** Whether the address has a zone by name still: the resolver found no interface of that name. */
internal fun IpAddress.hasNamedZone(): Boolean = this is IpAddress.V6 && zone is Zone.Named

/** The interface index a sockaddr holds for this zone. A name has none: whoever took the address from a caller looked it up. */
private fun Zone.scope(): Int =
    when (this) {
        Zone.None, is Zone.Named -> 0
        is Zone.Index -> index.value.toInt()
    }

private const val IPV4_BITS = 0xFFFFFFFFL

/**
 * The key a server binds, from where it was asked to: every address is the IPv6 wildcard (a dual-stack socket takes IPv4 at its
 * mapped addresses) except [Stack.V4Only], which is the IPv4 one; the port is 0 for an ephemeral bind.
 */
internal fun BindTo.toPathKey(): PathKey {
    val number =
        when (val p = port) {
            LocalPort.Ephemeral -> 0
            is LocalPort.At -> p.port.number
        }
    return when (val wanted = address) {
        is BindAddress.AnyAddress ->
            when (wanted.stack) {
                Stack.V4Only -> IpAddress.V4(0).pathKeyAt(number)
                Stack.Dual, Stack.V6Only -> IpAddress.V6(0L, 0L).pathKeyAt(number)
            }
        is BindAddress.Loopback -> (if (wanted.family == IpFamily.V4) IpAddress.LoopbackV4 else IpAddress.LoopbackV6).pathKeyAt(number)
        is BindAddress.At -> wanted.address.pathKeyAt(number)
    }
}
