package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind

/**
 * Whether a socket on this network is on [other]: one link by its handle. A VPN is named again under the handle it has when the platform
 * fills in, or changes, the transports it runs over: the tunnel, its address and every socket in it are the same.
 */
internal fun NetworkId.sameNetwork(other: NetworkId): Boolean =
    this == other ||
        (
            this is NetworkId.Link &&
                other is NetworkId.Link &&
                handle == other.handle &&
                kind is NetworkKind.Vpn &&
                other.kind is NetworkKind.Vpn
        )
