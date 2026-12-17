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
 * One end of a datagram route, as a value: the family, the port and the address bits. A route is a pair of them (the
 * local end and the peer end), on every send and every receive.
 *
 * The bits are a contract, the same on every platform and in every engine, so a key made from an address in text (an
 * SDP candidate, a STUN XOR-MAPPED-ADDRESS) equals the key an engine made from the datagram's source:
 * - IPv4 `a.b.c.d` is the number `0xAABBCCDD` in [lo] (so `127.0.0.1` is `0x7F000001`); [hi] is zero.
 * - IPv6 is two words in network order: [hi] holds the first eight bytes, [lo] the last eight, each as a big-endian number.
 * - [port] is the port as a number, 0 to 65535. [scope] tells apart one link-local address reached over two
 *   interfaces, which the bits alone would not; it is zero for IPv4 and for an address with no scope.
 *
 * [ipv4], [ipv6Hi] and [ipv6Lo] read the bits as unsigned numbers and refuse a key of another family, so an address is
 * never read out of the wrong half. It holds no byte array and is a plain class with value equality, so it is a map key and
 * costs one small object where it is made: an engine makes the key of a peer once and hands the same object for every datagram
 * of that peer (an engine that made one per datagram would allocate per datagram).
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
    /** The IPv4 address `a.b.c.d` as `0xAABBCCDD`. @throws IllegalStateException when [family] is not [PeerFamily.V4]. */
    val ipv4: UInt
        get() {
            check(family == PeerFamily.V4) { "not an IPv4 key: $family" }
            return lo.toUInt()
        }

    /** The first eight bytes of the IPv6 address, as a big-endian number. @throws IllegalStateException when [family] is not [PeerFamily.V6]. */
    val ipv6Hi: ULong
        get() {
            check(family == PeerFamily.V6) { "not an IPv6 key: $family" }
            return hi.toULong()
        }

    /** The last eight bytes of the IPv6 address, as a big-endian number. @throws IllegalStateException when [family] is not [PeerFamily.V6]. */
    val ipv6Lo: ULong
        get() {
            check(family == PeerFamily.V6) { "not an IPv6 key: $family" }
            return lo.toULong()
        }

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

        /**
         * The IPv4 address `a.b.c.d` given as `0xAABBCCDD`, on [port].
         *
         * @throws IllegalArgumentException when [port] is not 0 to 65535.
         */
        fun v4(
            port: Int,
            address: UInt,
        ): PeerKey = PeerKey(PeerFamily.V4, portOf(port), 0L, address.toLong(), 0)

        /**
         * As the [UInt] form, for [address] given as a `Long` (a literal such as `0x7F000001L`).
         *
         * @throws IllegalArgumentException when [port] is not 0 to 65535 or [address] is not in `0..0xFFFFFFFF`.
         */
        fun v4(
            port: Int,
            address: Long,
        ): PeerKey {
            require(address in 0L..MAX_V4) { "an IPv4 address is 32 bits: $address" }
            return PeerKey(PeerFamily.V4, portOf(port), 0L, address, 0)
        }

        /**
         * The IPv6 address whose first eight bytes are [hi] and last eight are [lo], each as a big-endian number, on [port],
         * with the interface index [scope] of a link-local address (zero when it has none).
         *
         * @throws IllegalArgumentException when [port] is not 0 to 65535 or [scope] is negative.
         */
        fun v6(
            port: Int,
            hi: Long,
            lo: Long,
            scope: Int = 0,
        ): PeerKey {
            require(scope >= 0) { "a scope id is not negative: $scope" }
            return PeerKey(PeerFamily.V6, portOf(port), hi, lo, scope)
        }

        private const val MAX_V4 = 0xFFFFFFFFL

        private fun portOf(port: Int): Int {
            require(port in 0..65535) { "a port is 0..65535: $port" }
            return port
        }
    }
}
