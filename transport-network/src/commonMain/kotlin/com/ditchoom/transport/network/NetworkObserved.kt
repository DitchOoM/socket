@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.network.NetworkState
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Layer
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Where
import com.ditchoom.outcome.Value

/** What the network monitor of a config ([withNetworkMonitor]) tells a config that `observe`s [Network]. */
@ExperimentalSansIoApi
public sealed interface NetworkObserved : Observed

/** The layer of the network monitor's facts: `config.observe(Network.Info, logger)`. */
@ExperimentalSansIoApi
public object Network : Layer<NetworkObserved>("Network", { it is NetworkObserved })

/**
 * The monitor reported [state]: [Level.Warning] when it is [NetworkState.Offline], else [Level.Info]. Told while a
 * session on the config waits to dial again, when the monitor runs; a connect never waits for it.
 */
@ExperimentalSansIoApi
@Value
public class NetworkChanged internal constructor(
    val state: NetworkState,
) : Fact(),
    NetworkObserved {
    override val level: Level get() = if (state == NetworkState.Offline) Level.Warning else Level.Info
    override val at: Where get() = Where.Network

    override fun write(out: FactWriter): Unit = out.put("state", state)
}
