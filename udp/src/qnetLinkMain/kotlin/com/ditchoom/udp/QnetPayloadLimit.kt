@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey

/** The payload the interface of the bound address [local] carries; unknown for a wildcard or an address no interface holds. */
internal fun QnetSocketCalls.payloadLimitOf(
    local: PeerKey,
    factory: BufferFactory,
): PayloadLimit {
    if (local.family == PeerFamily.Unknown || (local.hi == 0L && local.lo == 0L)) return PayloadLimit.Unknown
    val record = Scratch.of(factory, Qn.ADDRESS_BYTES)
    try {
        record.putKey(0, local)
        return payloadLimitOfMtu(local.family, interfaceMtu(record.address))
    } finally {
        record.free()
    }
}
