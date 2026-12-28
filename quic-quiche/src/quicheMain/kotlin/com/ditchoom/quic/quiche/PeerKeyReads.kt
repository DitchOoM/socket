package com.ditchoom.quic.quiche

import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Stack
import com.ditchoom.address.Zone
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.trace.TracePath
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.SockAddrLayout
import com.ditchoom.udp.SockAddrWire

/** The IP version of this key as a number, 4 or 6, or 0 where it names no address: what a token, a trace and quiche's readers hold. */
internal val PeerKey.version: Int
    get() =
        when (family) {
            PeerFamily.V4 -> 4
            PeerFamily.V6 -> 6
            PeerFamily.Unknown -> 0
        }

/** The key of the address whose version is [version] (4 or 6), as [version] on a key says it; any other names no address. */
internal fun peerKeyOf(
    version: Int,
    port: Int,
    hi: Long,
    lo: Long,
): PeerKey =
    when (version) {
        4 -> PeerKey.v4(port, lo)
        6 -> PeerKey.v6(port, hi, lo)
        else -> PeerKey.Unknown
    }

/** The same address on [port]. */
internal fun PeerKey.withPort(port: Int): PeerKey =
    when (family) {
        PeerFamily.V4 -> PeerKey.v4(port, lo)
        PeerFamily.V6 -> PeerKey.v6(port, hi, lo, scope)
        PeerFamily.Unknown -> this
    }

/** The wildcard of this address's family, on a port the system picks: what a socket that may leave from anywhere binds. */
internal fun PeerKey.anyOfItsFamily(): PeerKey =
    when (family) {
        PeerFamily.V4 -> PeerKey.v4(0, 0L)
        PeerFamily.V6 -> PeerKey.v6(0, 0L, 0L)
        PeerFamily.Unknown -> this
    }

/**
 * Whether this and [other] name one end: the same address and port, on the same interface where both name one. An address given with no
 * zone (a candidate from the peer's text) is the one a datagram came from on whatever link it did.
 */
internal fun PeerKey.isSameEnd(other: PeerKey): Boolean =
    port == other.port &&
        hi == other.hi &&
        lo == other.lo &&
        family == other.family &&
        (scope == other.scope || scope == 0 || other.scope == 0)

/**
 * This path as a trace records it, or null for a path of no address (family 0): a trace names a path only when it has one.
 * The trace model is neutral of this module, so the projection is made here, where [PeerKey] is known.
 */
internal fun PeerKey.toTracePath(): TracePath? =
    when (family) {
        PeerFamily.V4 -> TracePath(IpFamily.V4, port, hi, lo)
        PeerFamily.V6 -> TracePath(IpFamily.V6, port, hi, lo)
        PeerFamily.Unknown -> null
    }

/**
 * Decode the sockaddr at native pointer [addr] into an allocation-free [PeerKey].
 * Both sides of a routing comparison decode through the same [QuicheApi] backend,
 * so equality is consistent regardless of the unspecified byte order in [PeerKey].
 */
internal fun QuicheApi.decodePeerKey(addr: Long): PeerKey =
    when (sockAddrFamily(addr)) {
        4 -> PeerKey.v4(sockAddrPort(addr), sockAddrV4(addr))
        6 -> PeerKey.v6(sockAddrPort(addr), sockAddrV6Hi(addr), sockAddrV6Lo(addr))
        else -> PeerKey.Unknown
    }

/**
 * The [PeerKey] of the sockaddr whose bytes [u8] reads (offset to byte, low 8 bits), in [layout]: the one reader for
 * every source of sockaddr bytes that is not quiche's own struct (a buffer, a Network.framework copy). Inline, so a
 * lambda literal costs no object.
 */
@OptIn(ExperimentalDatagramApi::class)
internal inline fun peerKeyOf(
    layout: SockAddrLayout,
    u8: (Int) -> Int,
): PeerKey =
    when (SockAddrWire.familyOf(layout, u8)) {
        4 -> PeerKey.v4(SockAddrWire.port(u8), SockAddrWire.v4(u8))
        6 ->
            PeerKey.v6(SockAddrWire.port(u8), SockAddrWire.v6Hi(u8), SockAddrWire.v6Lo(u8))
        else -> PeerKey.Unknown
    }

/** The key of this address on [port], which may be 0 for a socket the system gives a port: a bind request, never a sent-to address. */
internal fun IpAddress.peerKeyAt(port: Int): PeerKey =
    when (this) {
        is IpAddress.V4 -> PeerKey.v4(port, bits.toLong() and IPV4_BITS)
        is IpAddress.V6 -> PeerKey.v6(port, hi, lo, zone.scope())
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
internal fun BindTo.toPeerKey(): PeerKey {
    val number =
        when (val p = port) {
            LocalPort.Ephemeral -> 0
            is LocalPort.At -> p.port.number
        }
    return when (val wanted = address) {
        is BindAddress.AnyAddress ->
            when (wanted.stack) {
                Stack.V4Only -> IpAddress.V4(0).peerKeyAt(number)
                Stack.Dual, Stack.V6Only -> IpAddress.V6(0L, 0L).peerKeyAt(number)
            }
        is BindAddress.Loopback -> (if (wanted.family == IpFamily.V4) IpAddress.LoopbackV4 else IpAddress.LoopbackV6).peerKeyAt(number)
        is BindAddress.At -> wanted.address.peerKeyAt(number)
    }
}
