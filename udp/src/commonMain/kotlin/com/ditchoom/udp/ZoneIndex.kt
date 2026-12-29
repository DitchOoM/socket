package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.InterfaceName
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Zone
import com.ditchoom.io.datagram.ERRNO_NOT_SURFACED

/** What the system answers for an interface's name. */
internal sealed interface InterfaceFound {
    /** The interface has this index now. */
    class At(
        val index: InterfaceIndex,
    ) : InterfaceFound

    /** No interface has the name now, or this platform lists none. */
    data object None : InterfaceFound
}

/** The interface named [name], asked of the system: a call that may take a lock of the system's, so never per datagram. */
internal expect fun interfaceNamed(name: InterfaceName): InterfaceFound

/**
 * This address with a zone given by name (`fe80::1%en0`) as the index a sockaddr holds (`fe80::1%3`); any other address is itself. A name no
 * interface has stays a name: whoever puts the address into a sockaddr sees that there is no index for it.
 */
internal fun IpAddress.withIndexedZone(): IpAddress =
    when (this) {
        is IpAddress.V4 -> this
        is IpAddress.V6 ->
            when (val named = zone) {
                Zone.None, is Zone.Index -> this
                is Zone.Named ->
                    when (val found = interfaceNamed(named.name)) {
                        is InterfaceFound.At -> IpAddress.V6(hi, lo, Zone.Index(found.index))
                        InterfaceFound.None -> this
                    }
            }
    }

/** Whether this address has a zone by name, which no sockaddr holds. */
internal fun IpAddress.hasNamedZone(): Boolean = this is IpAddress.V6 && zone is Zone.Named

/**
 * [address], which [this] asks to bind, with its zone as an index. A zone no interface has is an address this host does not hold, and is said
 * so: without its zone the address would be another one.
 */
internal fun BindTo.boundAt(address: IpAddress): IpAddress =
    address.withIndexedZone().also {
        if (it.hasNamedZone()) throw UdpBindException(this, UdpBindError.LocalAddressUnavailable(ERRNO_NOT_SURFACED))
    }
