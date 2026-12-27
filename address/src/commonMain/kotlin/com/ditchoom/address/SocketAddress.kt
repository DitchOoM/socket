package com.ditchoom.address

/**
 * One resolved endpoint: an address and a port. Platforms keep their pinned native form behind it (a `sockaddr` on native,
 * an interned `InetSocketAddress` on the JVM), so using one as a send target is a field read.
 *
 * **It is a map key**, whoever made it: `SocketAddress(ip, port)` in an app, the sender of a datagram, or the address a socket is
 * bound to. [equals] and [hashCode] are final and compare the endpoint, never the implementation:
 *
 * - The [port]s are equal, and the addresses are the same bits of the same family.
 * - **IPv4-mapped IPv6 is IPv4.** `[::ffff:192.0.2.7]:443` equals `192.0.2.7:443`: a socket of both families names an IPv4 peer by the
 *   first, and an app writes the second. [ip] itself stays as it was given, and [IpAddress] keeps the two apart.
 * - **The zone counts** (RFC 4007): `fe80::1%2`, `fe80::1%3` and `fe80::1` are three endpoints, since one link-local address is another
 *   host on every link. A zone by name ([Zone.Named]) is not looked up and equals only the same name; the sender of a datagram has
 *   the index ([Zone.Index]), and so has what a lookup answers.
 * - **The flow label** of an IPv6 packet says how it travels and not where to: it is no part of an address and is not kept.
 *
 * Comparing and hashing allocate nothing.
 */
public abstract class SocketAddress
    @InternalAddressApi
    constructor() {
        /** The IP address. */
        public abstract val ip: IpAddress

        /** The port. */
        public abstract val port: Port

        final override fun equals(other: Any?): Boolean =
            this === other || (other is SocketAddress && other.port == port && isOneHost(ip, other.ip))

        final override fun hashCode(): Int = 31 * hostHash(ip) + port.number

        /** `192.0.2.7:443`, `[2001:db8::1]:443`, `[fe80::1%3]:443`. */
        final override fun toString(): String = if (ip.family == IpFamily.V6) "[$ip]:$port" else "$ip:$port"

        public companion object {
            /** The endpoint [ip] on [port]; it cannot fail, both parts are already valid. */
            public operator fun invoke(
                ip: IpAddress,
                port: Port,
            ): SocketAddress = PlainSocketAddress(ip, port)
        }
    }

@OptIn(InternalAddressApi::class)
private class PlainSocketAddress(
    override val ip: IpAddress,
    override val port: Port,
) : SocketAddress()

/** Whether [a] and [b] are one address, an IPv4-mapped IPv6 address being the IPv4 one. */
private fun isOneHost(
    a: IpAddress,
    b: IpAddress,
): Boolean =
    when (a) {
        is IpAddress.V4 ->
            when (b) {
                is IpAddress.V4 -> a.bits == b.bits
                is IpAddress.V6 -> b.isMapped && b.lo.toInt() == a.bits
            }
        is IpAddress.V6 ->
            when (b) {
                is IpAddress.V4 -> a.isMapped && a.lo.toInt() == b.bits
                is IpAddress.V6 -> a.hi == b.hi && a.lo == b.lo && (a.zone == b.zone || a.isMapped)
            }
    }

/** The hash of [ip], one for an IPv4 address and its IPv4-mapped one. */
private fun hostHash(ip: IpAddress): Int =
    when (ip) {
        is IpAddress.V4 -> ip.bits
        is IpAddress.V6 -> if (ip.isMapped) ip.lo.toInt() else ip.hashCode()
    }
