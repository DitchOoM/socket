package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.candidatesFor

/**
 * The address a connection's peer is keyed by: [host] resolved through the platform's resolver, which
 * never blocks the caller's thread and which the caller's cancellation abandons at once.
 */
internal suspend fun peerAddressOf(host: Host): IpAddress =
    NameResolution.Platform
        .candidatesFor(host)
        .first()
