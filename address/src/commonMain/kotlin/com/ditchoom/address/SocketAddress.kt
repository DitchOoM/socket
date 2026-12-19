package com.ditchoom.address

/**
 * One resolved endpoint: an address and a port. Platforms keep their pinned native form behind it (a `sockaddr` on native,
 * an interned `InetSocketAddress` on the JVM), so using one as a send target is a field read.
 *
 * It is a map key (a demux routing table keys by peer): [equals] and [hashCode] compare the endpoint, so two of the same
 * implementation with the same [ip] and [port] are equal.
 */
public interface SocketAddress {
    /** The IP address. */
    public val ip: IpAddress

    /** The port. */
    public val port: Port

    public companion object {
        /** The endpoint [ip] on [port]; it cannot fail, both parts are already valid. */
        public operator fun invoke(
            ip: IpAddress,
            port: Port,
        ): SocketAddress = PlainSocketAddress(ip, port)
    }
}

private class PlainSocketAddress(
    override val ip: IpAddress,
    override val port: Port,
) : SocketAddress {
    override fun equals(other: Any?): Boolean = other is PlainSocketAddress && other.ip == ip && other.port == port

    override fun hashCode(): Int = 31 * ip.hashCode() + port.number

    override fun toString(): String = if (ip.family == IpFamily.V6) "[$ip]:$port" else "$ip:$port"
}
