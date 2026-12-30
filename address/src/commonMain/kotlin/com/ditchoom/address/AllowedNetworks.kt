package com.ditchoom.address

import com.ditchoom.outcome.Value

/**
 * Which networks of this device a connection may use. The answer belongs to who opens the socket: a dial takes a network that is allowed or is
 * refused, and never falls back to the system's default route.
 *
 * ```kotlin
 * AllowedNetworks.All
 * AllowedNetworks.only(InterfaceKind.Wifi, InterfaceKind.Wired)
 * AllowedNetworks.allBut(InterfaceKind.Cellular)
 * AllowedNetworks.only(InterfaceName("eth1"))
 * ```
 *
 * **Kinds and tunnels.** A kind is asked of what carries the traffic in the end: a VPN over Wi-Fi is Wi-Fi, one over Wi-Fi and mobile is both,
 * and whether a choice may go around a VPN is [AroundVpn]'s to say. A name or an address means exactly that interface, the tunnel's own or the one below it.
 */
public sealed interface AllowedNetworks {
    /** Every network; the system picks. */
    public data object All : AllowedNetworks

    /** The networks one of [matches] fits, and no other. */
    @Value
    public class Only internal constructor(
        public val matches: Set<NetworkMatch>,
    ) : AllowedNetworks

    /** Every network but those one of [matches] fits. */
    @Value
    public class AllBut internal constructor(
        public val matches: Set<NetworkMatch>,
    ) : AllowedNetworks

    public companion object {
        /** Only networks that [first] or one of [more] fits. */
        public fun only(
            first: NetworkMatch,
            vararg more: NetworkMatch,
        ): AllowedNetworks = Only(setOf(first, *more))

        /** Every network that neither [first] nor one of [more] fits. */
        public fun allBut(
            first: NetworkMatch,
            vararg more: NetworkMatch,
        ): AllowedNetworks = AllBut(setOf(first, *more))
    }
}

/** What names a network in [AllowedNetworks]: its [InterfaceKind] (a phone's way), or one interface, by [InterfaceName] or [InterfaceHolding] (a server's). */
public sealed interface NetworkMatch

/** The kinds of interface a network can be chosen by. */
public sealed interface InterfaceKind : NetworkMatch {
    /** Wi-Fi. */
    public data object Wifi : InterfaceKind

    /** Mobile data. */
    public data object Cellular : InterfaceKind

    /** A cable: Ethernet. */
    public data object Wired : InterfaceKind
}

/**
 * The interface that holds [address] now, in whichever form the system writes it: an IPv4-mapped IPv6 address is the IPv4 one, and an address
 * with no zone is that address on any interface.
 */
@Value
public class InterfaceHolding(
    public val address: IpAddress,
) : NetworkMatch

/** What is known of one network of this device, for `AllowedNetworks.allows`. */
@InternalAddressApi
@Value
public class NetworkTraits(
    public val carriedBy: CarriedBy,
    public val named: InterfaceNamed,
    public val addresses: Set<IpAddress>,
)

/** What is known of the name of a network's interface. */
@InternalAddressApi
public sealed interface InterfaceNamed {
    @InternalAddressApi
    @Value
    public class As(
        public val name: InterfaceName,
    ) : InterfaceNamed

    /** The system does not say. */
    @InternalAddressApi
    public data object Untold : InterfaceNamed
}

/** What kind of interface carries a network's traffic in the end: a tunnel's is that of the networks below it. */
@InternalAddressApi
public sealed interface CarriedBy {
    /** [first], and for a tunnel over several networks [others] too. */
    @InternalAddressApi
    @Value
    public class Kinds(
        public val first: InterfaceKind,
        public val others: Set<InterfaceKind> = emptySet(),
    ) : CarriedBy

    /** An interface that is none of the kinds: a virtual switch, Bluetooth. */
    @InternalAddressApi
    public data object AnotherKind : CarriedBy

    /** The system does not say. */
    @InternalAddressApi
    public data object Untold : CarriedBy
}

/** Whether a network may be used. */
@InternalAddressApi
public enum class NetworkVerdict {
    Allowed,
    Forbidden,

    /** The choice goes by a kind, and the system does not say this network's. */
    KindUntold,

    /** The choice goes by an interface's name, and the system does not say this network's. */
    NameUntold,
}

/** Whether a connection with this choice may use [network]. What is not known is told as that, never as allowed. */
@InternalAddressApi
public fun AllowedNetworks.verdictOn(network: NetworkTraits): NetworkVerdict =
    when (this) {
        AllowedNetworks.All -> NetworkVerdict.Allowed
        is AllowedNetworks.Only -> if (namesOrHolds(network, matches)) NetworkVerdict.Allowed else onlyByKind(network)
        is AllowedNetworks.AllBut -> if (namesOrHolds(network, matches)) NetworkVerdict.Forbidden else allButByKind(network)
    }

@OptIn(InternalAddressApi::class)
private fun AllowedNetworks.Only.onlyByKind(network: NetworkTraits): NetworkVerdict {
    val by = network.carriedBy
    return when {
        by is CarriedBy.Kinds && by.first in matches && matches.containsAll(by.others) -> NetworkVerdict.Allowed
        by is CarriedBy.Untold && matches.any { it is InterfaceKind } -> NetworkVerdict.KindUntold
        else -> unlessUnnamed(network, matches, NetworkVerdict.Forbidden)
    }
}

@OptIn(InternalAddressApi::class)
private fun AllowedNetworks.AllBut.allButByKind(network: NetworkTraits): NetworkVerdict {
    val by = network.carriedBy
    return when {
        by is CarriedBy.Kinds && (by.first in matches || by.others.any { it in matches }) -> NetworkVerdict.Forbidden
        by is CarriedBy.Untold && matches.any { it is InterfaceKind } -> NetworkVerdict.KindUntold
        else -> unlessUnnamed(network, matches, NetworkVerdict.Allowed)
    }
}

/** [verdict], if no name is asked for that is not known. */
@OptIn(InternalAddressApi::class)
private fun unlessUnnamed(
    network: NetworkTraits,
    matches: Set<NetworkMatch>,
    verdict: NetworkVerdict,
): NetworkVerdict =
    if (network.named is InterfaceNamed.Untold && matches.any { it is InterfaceName }) NetworkVerdict.NameUntold else verdict

/** Whether one of [matches] is [network]'s own interface, by its name or an address of it. A kind is none. */
@OptIn(InternalAddressApi::class)
private fun namesOrHolds(
    network: NetworkTraits,
    matches: Set<NetworkMatch>,
): Boolean =
    matches.any {
        when (it) {
            is InterfaceKind -> false
            is InterfaceName -> network.named == InterfaceNamed.As(it)
            is InterfaceHolding -> network.addresses.any { held -> isTheSame(it.address, held, network.named) }
        }
    }

/**
 * Whether [asked] and [held] are one address of the interface [named]: IPv4 in its IPv6 form is IPv4, and a zone tells two only where both
 * have one that can be compared, a zone by name being the interface's own name.
 */
@OptIn(InternalAddressApi::class)
private fun isTheSame(
    asked: IpAddress,
    held: IpAddress,
    named: InterfaceNamed,
): Boolean {
    val a = asked.unmapped()
    val b = held.unmapped()
    if (a.withoutZone() != b.withoutZone()) return false
    if (a !is IpAddress.V6 || b !is IpAddress.V6) return true
    val zone = a.zone
    return zone == Zone.None ||
        b.zone == Zone.None ||
        zone == b.zone ||
        (zone is Zone.Named && named == InterfaceNamed.As(zone.name))
}
