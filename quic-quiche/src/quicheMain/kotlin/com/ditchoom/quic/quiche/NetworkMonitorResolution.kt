package com.ditchoom.quic.quiche

import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.shared
import com.ditchoom.quic.NetworkMonitorSource
import com.ditchoom.quic.QuicOptions

/**
 * The one [NetworkMonitor] a connection observes, resolved from [QuicOptions.networkMonitor] once per
 * connection and shared by every consumer of it (route reactor, trace tap, network observation), so
 * their `ObservationSequence`s index the same stream.
 *
 * Neither case is owned here: [NetworkMonitorSource.Supplied] is the caller's and the process default
 * belongs to whoever installed it, so nothing here closes either.
 */
internal suspend fun resolveNetworkMonitor(source: NetworkMonitorSource): NetworkMonitor =
    when (source) {
        NetworkMonitorSource.ProcessDefault -> NetworkMonitor.shared()
        is NetworkMonitorSource.Supplied -> source.monitor
    }
