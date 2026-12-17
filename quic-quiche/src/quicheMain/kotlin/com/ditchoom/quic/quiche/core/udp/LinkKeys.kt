package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.PathKey

/** The link's name for this address. */
@OptIn(InternalIoApi::class)
internal fun PathKey.toPeerKey(): PeerKey =
    when (family) {
        4 -> PeerKey.v4(port, lo)
        6 -> PeerKey.v6(port, hi, lo)
        else -> PeerKey.Unknown
    }

/** The core's name for the address a link reports. */
@OptIn(InternalIoApi::class)
internal fun PeerKey.toPathKey(): PathKey =
    when (family) {
        PeerFamily.V4 -> PathKey(family = 4, port = port, hi = 0L, lo = lo)
        PeerFamily.V6 -> PathKey(family = 6, port = port, hi = hi, lo = lo)
        PeerFamily.Unknown -> PathKey(family = 0, port = port, hi = 0L, lo = 0L)
    }
