package com.ditchoom.testkit.osnet

import com.ditchoom.transport.trace.net.TracedNetworkId
import com.ditchoom.transport.trace.net.TracedNetworkKind
import com.ditchoom.transport.trace.net.TracedNetworkState
import com.ditchoom.transport.trace.osnet.OsLink
import com.ditchoom.transport.trace.osnet.OsNetworkFacts

/**
 * What a walk calls "this network", so a table can say which network an echo's round trip, or a
 * stall, belonged to: the link's kind, its IPv4 address class, and for a Wi-Fi a token that tells
 * one Wi-Fi from another.
 *
 * Neither the SSID nor an address: reading an SSID on iOS needs the Access WiFi Information
 * entitlement, which this app does not have, and an address does not belong in a log that is shared.
 * The token is a hash of the interface name and the link's subnet (the IPv4 /24, else the IPv6 /64)
 * under [salt], a random string the app makes once and keeps, so it is stable for one phone and
 * meaningless to anyone else. Two Wi-Fi networks that hand out the same subnet cannot be told apart
 * (two home routers on 192.168.1.0/24 read as one): the label names a network as far as the OS lets
 * an unentitled app see it, and no further. Cellular carries no token: its addresses change at every
 * reattach, and one carrier on one phone is one network to a walk.
 */
public class NetworkLabel(
    private val salt: String,
) {
    /** The label, in the form a log line carries it: `kind/ipv4-class/token`, and which families the link has. */
    public data class Label(
        val kind: String,
        val ipv4: String,
        val token: String,
        val families: String,
    ) {
        /** `wifi/private/3fa91c`: no spaces, so it is one `net=` field. */
        public val text: String get() = "$kind/$ipv4/$token"
    }

    public fun of(facts: OsNetworkFacts): Label {
        val kind = kindOf(facts.state)
        val link = carrier(kind, facts.links)
        val addresses = link?.addresses.orEmpty().map { it.lowercase() }
        val v4 = addresses.filter { '.' in it && !it.startsWith("169.254.") }
        val v6 =
            addresses.filter {
                ':' in it &&
                    !it.startsWith("fe8") &&
                    !it.startsWith("fe9") &&
                    !it.startsWith("fea") &&
                    !it.startsWith("feb")
            }
        val families =
            when {
                v4.isNotEmpty() && v6.isNotEmpty() -> "v4+v6"
                v4.isNotEmpty() -> "v4"
                v6.isNotEmpty() -> "v6"
                else -> "none"
            }
        val ipv4 = v4.firstOrNull()?.let(::ipv4Class) ?: "none"
        val subnet = v4.firstOrNull()?.let(::slash24) ?: v6.firstOrNull()?.let(::slash64)
        val token = if (kind == "wifi" && link != null && subnet != null) hash("${link.name}|$subnet") else "-"
        return Label(kind, ipv4, token, families)
    }

    /** Six hex digits of a salted FNV-1a: stable per phone and network, and not a way back to the subnet. */
    private fun hash(text: String): String {
        var h = -0x340d631b7bdddcdbL // FNV-1a 64-bit offset basis
        for (c in "$salt|$text") {
            h = (h xor c.code.toLong()) * 0x100000001b3L
        }
        return (h ushr 24).toString(16).padStart(10, '0').takeLast(6)
    }

    private fun kindOf(state: TracedNetworkState): String =
        when (state) {
            TracedNetworkState.Unknown -> "unknown"
            TracedNetworkState.Offline -> "offline"
            is TracedNetworkState.Up ->
                when (val id = state.id) {
                    TracedNetworkId.Unidentified -> "unknown"
                    is TracedNetworkId.KindOnly -> kindName(id.kind)
                    is TracedNetworkId.Link -> kindName(id.kind)
                }
        }

    private fun kindName(kind: TracedNetworkKind): String =
        when (kind) {
            TracedNetworkKind.Wifi -> "wifi"
            TracedNetworkKind.Cellular -> "cell"
            TracedNetworkKind.Ethernet -> "eth"
            is TracedNetworkKind.Vpn -> "vpn"
            is TracedNetworkKind.Other -> "other"
        }

    /** The link that carries [kind], by the interface names the platforms give: en0 / wlan0, pdp_ip0 / rmnet. */
    private fun carrier(
        kind: String,
        links: List<OsLink>,
    ): OsLink? {
        val prefixes =
            when (kind) {
                "wifi" -> listOf("en", "wlan", "wifi")
                "cell" -> listOf("pdp_ip", "rmnet", "ccmni", "wwan")
                "eth" -> listOf("eth", "en")
                else -> return null
            }
        val named = links.filter { link -> prefixes.any { link.name.startsWith(it) } }
        return named.firstOrNull { link -> link.addresses.any { '.' in it && !it.startsWith("169.254.") } } ?: named.firstOrNull()
    }

    private fun ipv4Class(address: String): String {
        val octets = address.split('.').mapNotNull { it.toIntOrNull() }
        if (octets.size != 4) return "none"
        val (a, b) = octets
        return when {
            a == 100 && b in 64..127 -> "cgnat"
            a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31) -> "private"
            else -> "global"
        }
    }

    private fun slash24(address: String): String = address.substringBeforeLast('.')

    private fun slash64(address: String): String =
        if ("::" in address) address.substringBefore("::") else address.split(':').take(4).joinToString(":")
}
