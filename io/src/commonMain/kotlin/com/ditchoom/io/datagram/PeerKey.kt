package com.ditchoom.io.datagram

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.address.Zone
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.EngineApi

/** Which address family a [PeerKey] holds. */
@EngineApi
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
@EngineApi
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

    @EngineApi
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
         * with the interface index [scope] of a link-local address (zero when it has none). An IPv4-mapped address (`::ffff:a.b.c.d`) is
         * the IPv4 key `a.b.c.d` ([PeerFamily.V4], scope dropped): one peer is one key on every engine, whichever way its socket reports it.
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
            if (hi == 0L && (lo ushr Int.SIZE_BITS) == MAPPED_PREFIX) return PeerKey(PeerFamily.V4, portOf(port), 0L, lo and MAX_V4, 0)
            return PeerKey(PeerFamily.V6, portOf(port), hi, lo, scope)
        }

        /**
         * The key of [address], made once where the address is made: the per-packet paths keep the key.
         *
         * @throws UnresolvedZone when [address] has a zone by name, which only a system call turns into the index a key holds.
         */
        fun of(address: SocketAddress): PeerKey =
            when (val ip = address.ip) {
                is IpAddress.V4 -> v4(address.port.number, ip.bits.toUInt())
                is IpAddress.V6 ->
                    when (val zone = ip.zone) {
                        Zone.None -> v6(address.port.number, ip.hi, ip.lo)
                        is Zone.Index -> v6(address.port.number, ip.hi, ip.lo, zone.index.value.toInt())
                        is Zone.Named -> throw UnresolvedZone(zone.name.value)
                    }
            }

        private const val MAX_V4 = 0xFFFFFFFFL

        /** The 16 bits that follow 80 zero bits in an IPv4-mapped IPv6 address (`::ffff:a.b.c.d`). */
        private const val MAPPED_PREFIX = 0xFFFFL

        private fun portOf(port: Int): Int {
            require(port in 0..65535) { "a port is 0..65535: $port" }
            return port
        }
    }
}

/** A key made of an address whose zone is an interface name: the key holds an interface index, and the name has none yet. */
@InternalIoApi
class UnresolvedZone(
    val name: String,
) : IllegalArgumentException("the zone '$name' is an interface name; a key holds its index")

/** What a [PeerKey] names as an endpoint. */
@EngineApi
sealed interface PeerAddress {
    /** The key names no endpoint: no address ([PeerFamily.Unknown]), or port 0 (a socket not yet bound). */
    data object NoEndpoint : PeerAddress

    /** The key names [address]. */
    class Endpoint(
        val address: SocketAddress,
    ) : PeerAddress
}

/** This key as an endpoint, made once, off the per-packet paths. */
@EngineApi
fun PeerKey.endpoint(): PeerAddress =
    if (port == 0) {
        PeerAddress.NoEndpoint
    } else {
        when (family) {
            PeerFamily.Unknown -> PeerAddress.NoEndpoint
            PeerFamily.V4 -> PeerAddress.Endpoint(SocketAddress(IpAddress.V4(lo.toInt()), Port(port)))
            PeerFamily.V6 ->
                PeerAddress.Endpoint(
                    SocketAddress(
                        IpAddress.V6(hi, lo, if (scope == 0) Zone.None else Zone.Index(InterfaceIndex(scope.toLong()))),
                        Port(port),
                    ),
                )
        }
    }
