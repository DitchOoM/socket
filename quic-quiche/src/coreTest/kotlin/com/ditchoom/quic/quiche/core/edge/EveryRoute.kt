package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.transport.network.AllowedRoutes

/** The routes of a connection that may use every network, for a test that opens its socket itself. */
internal val EVERY_ROUTE =
    AllowedRoutes(
        AllowedNetworks.All,
        QUIC_AROUND_VPN,
        Dialed.Target(Dial("192.0.2.1", 443)),
        NetworkMonitor.AlwaysAvailable,
    )
