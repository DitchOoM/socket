package com.ditchoom.network

import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpParse
import com.ditchoom.outcome.Value

/**
 * Which local addresses each link carries, keyed by the [NetworkId] [NetworkMonitor.state] names that
 * link with — the value side of [NetworkMonitor.linkAddresses].
 *
 * It answers one question: given the local address a socket is bound on, which link is that socket
 * on. The platform's default route can move before the monitor names the new link, so a socket opened
 * on the default route is not necessarily on the link the monitor names; its bound address is what
 * says where it is.
 */
sealed interface LinkAddresses {
    /** This monitor does not report which addresses a link carries. */
    data object NotReported : LinkAddresses

    /**
     * The links this monitor knows and the addresses each one carries, as of its latest observation. A
     * link the monitor does not know is absent, so an address no entry holds is claimed by no link the
     * monitor knows.
     */
    @Value
    class Reported(
        val byLink: Map<NetworkId, Set<IpAddress>>,
    ) : LinkAddresses
}

/** Which link, if any, carries a local address — the answer [LinkAddresses.ownerOf] gives. */
sealed interface AddressOwner {
    /** The monitor does not report addresses, so it cannot say. */
    data object NotReported : AddressOwner

    /** The monitor reports addresses and none of its links carries this one. */
    data object Unclaimed : AddressOwner

    /** The link [id] carries the address. */
    @Value
    class Link(
        val id: NetworkId,
    ) : AddressOwner
}

/** The link that carries [address]; the address is compared in the form [asLinkAddress] gives. */
fun LinkAddresses.ownerOf(address: IpAddress): AddressOwner =
    when (this) {
        LinkAddresses.NotReported -> AddressOwner.NotReported
        is LinkAddresses.Reported ->
            byLink.entries
                .firstOrNull { address.asLinkAddress() in it.value }
                ?.let { AddressOwner.Link(it.key) }
                ?: AddressOwner.Unclaimed
    }

/**
 * An address in the one form links are compared in, so every spelling of one address is one value: an IPv4-mapped IPv6
 * address (`::ffff:192.0.2.7`, which a dual-stack socket reports) is its IPv4, and an IPv6 address has no `%zone`.
 */
fun IpAddress.asLinkAddress(): IpAddress = unmapped().withoutZone()

/** The IP addresses among [literals], each as [asLinkAddress]; a literal that is none (a host name, or malformed) names no address and is left out. */
internal fun linkAddressesOf(literals: Iterable<String>): Set<IpAddress> =
    literals.mapNotNullTo(LinkedHashSet()) {
        when (val parsed = IpAddress.parse(it)) {
            is IpParse.Parsed -> parsed.address.asLinkAddress()
            is IpParse.Invalid -> null
        }
    }
