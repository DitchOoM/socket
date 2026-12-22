@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal

/** How this host's dual-stack wildcard bind holds its port. */
internal enum class DualStackPorts {
    /** In both tables: an IPv4 socket on the same port is refused, whoever comes first. */
    HeldInBoth,

    /** In the IPv6 table alone: see [drawnFromIpv4Table]. */
    HeldInIpv6Alone,
    ;

    companion object {
        val ofThisHost: DualStackPorts =
            when (HostErrnos.current) {
                HostErrnos.Darwin -> HeldInIpv6Alone
                HostErrnos.Linux, HostErrnos.Windows, HostErrnos.Unknown -> HeldInBoth
            }
    }
}

/** What the IPv4 table said of a port. */
internal sealed interface Ipv4Table {
    /** [port] is free there: the one asked for, or one it drew. */
    class Free(
        val port: Int,
    ) : Ipv4Table

    class Refused(
        val refusal: DatagramRefusal,
    ) : Ipv4Table
}

/**
 * On Darwin a dual-stack wildcard bind does not own the IPv4 half of its port: an unrelated IPv4 wildcard socket may hold the same one
 * and take the IPv4 datagrams the dual-stack socket was named for. So the port comes from the IPv4 table first: [probe] opens an IPv4
 * wildcard there and closes it again before [bind] runs, as the JDK-channel UDP socket does. A port that was [wanted] is asked once and
 * refused where that half is held; for 0 any will do, drawn again while the IPv6 table holds ([inUse]) what the IPv4 one gave. Linux binds
 * the IPv4 wildcard too, and is not exposed.
 */
internal inline fun <T> drawnFromIpv4Table(
    wanted: Int,
    probe: (Int) -> Ipv4Table,
    refused: (DatagramRefusal) -> T,
    inUse: (T) -> Boolean,
    bind: (Int) -> T,
): T {
    var drawn = 0
    while (true) {
        val port =
            when (val table = probe(wanted)) {
                is Ipv4Table.Refused -> return refused(table.refusal)
                is Ipv4Table.Free -> table.port
            }
        val made = bind(port)
        drawn++
        if (wanted != 0 || drawn == MAX_DRAWS || !inUse(made)) return made
    }
}

internal const val MAX_DRAWS = 8
