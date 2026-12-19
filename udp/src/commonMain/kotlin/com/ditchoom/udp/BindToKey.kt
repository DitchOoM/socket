@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Stack
import com.ditchoom.address.Zone
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey

private const val LOOPBACK_V4 = 0x7F000001L

/**
 * The bind request a datagram engine takes for [this]: setup-time only, a key of the route's local end. A wildcard on an ephemeral
 * port is the key of no family, which an engine reads as the dual-stack wildcard (or the IPv4 one where the host has no IPv6).
 */
internal fun BindTo.toLinkKey(): PeerKey {
    val number =
        when (val p = port) {
            LocalPort.Ephemeral -> 0
            is LocalPort.At -> p.port.number
        }
    return when (val a = address) {
        is BindAddress.AnyAddress ->
            when (a.stack) {
                Stack.Dual -> if (number == 0) PeerKey.Unknown else PeerKey.v6(number, 0L, 0L)
                Stack.V4Only -> PeerKey.v4(number, 0L)
                Stack.V6Only -> PeerKey.v6(number, 0L, 0L)
            }
        is BindAddress.Loopback -> if (a.family == IpFamily.V4) PeerKey.v4(number, LOOPBACK_V4) else PeerKey.v6(number, 0L, 1L)
        is BindAddress.At ->
            when (val ip = a.address) {
                is IpAddress.V4 -> PeerKey.v4(number, ip.bits.toUInt())
                is IpAddress.V6 ->
                    when (val zone = ip.zone) {
                        is Zone.Index -> PeerKey.v6(number, ip.hi, ip.lo, zone.index.value.toInt())
                        Zone.None, is Zone.Named -> PeerKey.v6(number, ip.hi, ip.lo)
                    }
            }
    }
}
