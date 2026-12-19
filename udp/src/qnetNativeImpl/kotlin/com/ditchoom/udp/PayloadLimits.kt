@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.udp.qnet.udp_interface_mtu
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toLong

private const val IPV4_UDP_HEADER = 28
private const val IPV6_UDP_HEADER = 48
private const val MAX_UDP_PAYLOAD = 65_507
private const val RECORD_ADDRESS_BYTES = 24

/** The payload the bound address's interface carries: its MTU less the IP and UDP headers; unknown for a wildcard or an unlisted interface. */
internal fun payloadLimitOf(local: PeerKey): PayloadLimit {
    if (local.family == PeerFamily.Unknown || (local.hi == 0L && local.lo == 0L)) return PayloadLimit.Unknown
    val mtu =
        memScoped {
            val record = allocArray<UByteVar>(RECORD_ADDRESS_BYTES)
            putKey(record.toLong(), local)
            udp_interface_mtu(record)
        }
    val header = if (local.family == PeerFamily.V6) IPV6_UDP_HEADER else IPV4_UDP_HEADER
    return if (mtu > header) PayloadLimit.of(minOf(mtu - header, MAX_UDP_PAYLOAD)) else PayloadLimit.Unknown
}
