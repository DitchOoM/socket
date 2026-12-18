package com.ditchoom.quic.quiche.link

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.udp.BatchCapability
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.ArrivedOn
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketClosed
import com.ditchoom.quic.quiche.core.udp.UdpError
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.MAX_CACHED_TARGETS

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
    if (family == PeerFamily.V4) {
        PathKey(family = 4, port = port, hi = 0L, lo = lo)
    } else if (family == PeerFamily.V6) {
        PathKey(family = 6, port = port, hi = hi, lo = lo)
    } else {
        PathKey(family = 0, port = port, hi = 0L, lo = 0L)
    }
