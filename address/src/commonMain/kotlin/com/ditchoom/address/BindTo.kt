package com.ditchoom.address

import com.ditchoom.outcome.Value

/** Where a bind listens: which local address, and which port. */
@Value
public class BindTo(
    public val address: BindAddress,
    public val port: LocalPort,
) {
    override fun toString(): String =
        when (address) {
            is BindAddress.AnyAddress -> "*:$port"
            is BindAddress.Loopback -> if (address.family == IpFamily.V6) "[::1]:$port" else "127.0.0.1:$port"
            is BindAddress.At -> if (address.address.family == IpFamily.V6) "[${address.address}]:$port" else "${address.address}:$port"
        }

    public companion object {
        /** Every local address, both families where the platform can (the default for TCP, UDP and QUIC). */
        public fun anyAddress(
            port: LocalPort,
            stack: Stack = Stack.Dual,
        ): BindTo = BindTo(BindAddress.AnyAddress(stack), port)

        /** Every local address on exactly [port]. */
        public fun anyAddress(
            port: Port,
            stack: Stack = Stack.Dual,
        ): BindTo = anyAddress(LocalPort.At(port), stack)

        /** The loopback address of [family] only. */
        public fun loopback(
            port: LocalPort,
            family: IpFamily = IpFamily.V4,
        ): BindTo = BindTo(BindAddress.Loopback(family), port)

        /** The loopback address of [family] on exactly [port]. */
        public fun loopback(
            port: Port,
            family: IpFamily = IpFamily.V4,
        ): BindTo = loopback(LocalPort.At(port), family)

        /** One local address. */
        public fun at(
            address: IpAddress,
            port: LocalPort,
        ): BindTo = BindTo(BindAddress.At(address), port)

        /** One local address on exactly [port]. */
        public fun at(
            address: IpAddress,
            port: Port,
        ): BindTo = at(address, LocalPort.At(port))

        /** Every local address on a port the system picks: tests and servers that publish the port they got. */
        public val Ephemeral: BindTo = anyAddress(LocalPort.Ephemeral)
    }
}

/** Which local address a bind listens on. */
public sealed interface BindAddress {
    /** Every local address, of the families [stack] says. */
    @Value
    public class AnyAddress(
        public val stack: Stack,
    ) : BindAddress

    /** The loopback address of [family]. */
    @Value
    public class Loopback(
        public val family: IpFamily,
    ) : BindAddress

    /** [address]. */
    @Value
    public class At(
        public val address: IpAddress,
    ) : BindAddress
}

/** Which families a wildcard bind takes. The platforms differ (a Darwin dual-stack wildcard UDP bind is not Linux's), so it is named. */
public enum class Stack {
    /** One socket for both families where the platform can. */
    Dual,

    /** IPv4 only: `0.0.0.0`. */
    V4Only,

    /** IPv6 only: `::` with no IPv4-mapped addresses. */
    V6Only,
}
