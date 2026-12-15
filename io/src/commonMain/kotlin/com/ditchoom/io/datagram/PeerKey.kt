package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi

/** Which address family a [PeerKey] holds. */
@InternalIoApi
enum class PeerFamily {
    /** No address: the key of a socket not yet bound, or of a sockaddr in a family this library does not carry. */
    Unknown,
    V4,
    V6,
}

/**
 * One end of a datagram route, as a value that is compared and never turned back into an address: the family, the port
 * and the address bits. A route is a pair of them (the local end and the peer end), on every send and every receive.
 *
 * [hi] and [lo] are the raw address bits. An IPv4 address is packed into [lo] and [hi] is zero; an IPv6 address fills
 * both. [scope] tells apart one link-local address reached over two interfaces, which [hi] and [lo] alone would not. Their byte order is unspecified on purpose, so two decodes of the same sockaddr are equal and two distinct
 * addresses are not; a key made by one decoder is only comparable with one made by the same decoder. It holds no byte
 * array and is a plain class with value equality, so it is a map key and costs one small object where it is made.
 */
@InternalIoApi
class PeerKey private constructor(
    val family: PeerFamily,
    val port: Int,
    val hi: Long,
    val lo: Long,
    /** The IPv6 scope id (the interface index of a link-local address); `0` when the address has none, and always for IPv4. */
    val scope: Int,
) {
    override fun equals(other: Any?): Boolean =
        other is PeerKey &&
            family == other.family &&
            port == other.port &&
            hi == other.hi &&
            lo == other.lo &&
            scope == other.scope

    override fun hashCode(): Int {
        var h = family.ordinal
        h = 31 * h + port
        h = 31 * h + (hi xor (hi ushr Int.SIZE_BITS)).toInt()
        h = 31 * h + (lo xor (lo ushr Int.SIZE_BITS)).toInt()
        h = 31 * h + scope
        return h
    }

    override fun toString(): String =
        if (family ==
            PeerFamily.Unknown
        ) {
            "PeerKey(unknown)"
        } else {
            "PeerKey($family port=$port hi=$hi lo=$lo scope=$scope)"
        }

    @InternalIoApi
    companion object {
        /** The key of no address. */
        val Unknown: PeerKey = PeerKey(PeerFamily.Unknown, 0, 0L, 0L, 0)

        fun v4(
            port: Int,
            address: Long,
        ): PeerKey = PeerKey(PeerFamily.V4, port, 0L, address, 0)

        fun v6(
            port: Int,
            hi: Long,
            lo: Long,
            scope: Int = 0,
        ): PeerKey = PeerKey(PeerFamily.V6, port, hi, lo, scope)
    }
}
