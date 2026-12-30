@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Zone
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.nodeModule

/**
 * An address as Node takes it. libuv (`uv_ip6_addr`) reads a zone in one form only, a name on unix and a number on Windows, and drops one it
 * cannot read without a word: the call then goes to the address with no zone. `os.networkInterfaces()` is Node's only list of both, and has
 * the interfaces that are up and have an address.
 */
internal sealed interface NodeAddress {
    /** What to hand Node: [text]. */
    class Text(
        val text: String,
    ) : NodeAddress

    /** Node lists no interface [zone], and cannot be told of it in the form it was given. */
    class NoInterface(
        val zone: Zone,
    ) : NodeAddress
}

/** One IPv6 address's interface, as `os.networkInterfaces()` lists it. */
internal class NodeInterface(
    val name: String,
    val scope: Long,
)

internal fun nodeAddress(
    address: IpAddress,
    host: NodeHost,
    interfaces: () -> List<NodeInterface>,
): NodeAddress {
    val zone = if (address is IpAddress.V6) address.zone else Zone.None
    val bare = address.toString().substringBefore('%')
    return when (zone) {
        Zone.None -> NodeAddress.Text(address.toString())
        is Zone.Named ->
            when (host) {
                NodeHost.Mac, NodeHost.Other -> NodeAddress.Text(address.toString())
                NodeHost.Windows -> interfaces().filter { it.name == zone.name.value }.asText(zone) { "$bare%${it.scope}" }
            }
        is Zone.Index ->
            when (host) {
                NodeHost.Mac, NodeHost.Other -> interfaces().filter { it.scope == zone.index.value }.asText(zone) { "$bare%${it.name}" }
                NodeHost.Windows -> NodeAddress.Text(address.toString())
            }
    }
}

private fun List<NodeInterface>.asText(
    zone: Zone,
    text: (NodeInterface) -> String,
): NodeAddress = if (isEmpty()) NodeAddress.NoInterface(zone) else NodeAddress.Text(text(first()))

/** Whether [address] carries a zone that Node lists no interface for. */
internal fun zoneIsMissing(
    address: IpAddress,
    interfaces: List<NodeInterface>,
): Boolean =
    when (val zone = if (address is IpAddress.V6) address.zone else Zone.None) {
        Zone.None -> false
        is Zone.Named -> interfaces.none { it.name == zone.name.value }
        is Zone.Index -> interfaces.none { it.scope == zone.index.value }
    }

/** The interfaces that have a link-local address, now. */
internal fun nodeInterfaces(): List<NodeInterface> {
    val listed = nodeModule("os").networkInterfaces()
    val found = mutableListOf<NodeInterface>()
    for (name in js("Object.keys")(listed).unsafeCast<Array<String>>()) {
        for (entry in listed[name].unsafeCast<Array<dynamic>>()) {
            // Node 18.0 to 18.3 gave the family as a number.
            val v6 = entry.family == "IPv6" || entry.family == 6
            if (v6 && entry.scopeid != 0) found += NodeInterface(name, entry.scopeid.unsafeCast<Int>().toLong())
        }
    }
    return found
}
