@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.shared
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Watch
import com.ditchoom.transport.RedialHints
import com.ditchoom.transport.TransportConfig
import com.ditchoom.address.Dial

/**
 * This configuration, hearing the network while a session on it waits to dial again: the network worth trying or another
 * network means dial now (paced; see `Reconnect.withHintPace`), no network means the slow offline pace. A one-off
 * `connect` never reads it: it always dials and answers by its own timeout, since a monitor can be late or wrong.
 *
 * What the monitor reports while a session waits is told to the config's observer as [NetworkChanged]. A UI that shows
 * the network all the time collects [NetworkMonitor.state] itself. The monitor starts at the first wait, not before, and the default is the process-shared one, which nothing here closes.
 * [network] chooses another (a test's); one that cannot be had (Android without `ACCESS_NETWORK_STATE`, say) or
 * [NetworkMonitor.AlwaysAvailable] means the plain backoff, never an error.
 *
 * ```
 * val config = TransportConfig.Default.withNetworkMonitor()
 * Session(MqttMachines(), Limits.Default, Reconnect.Default).runOn(TcpConnection.transport(Dial("broker.example.com", 1883), config))
 * ```
 */
@ExperimentalSansIoApi
public fun TransportConfig.withNetworkMonitor(network: suspend () -> NetworkMonitor = { NetworkMonitor.shared() }): TransportConfig =
    withRedialHints(NetworkHints(NetworkRedial(network)))

private class NetworkHints(
    private val redials: NetworkRedial,
) : RedialHints {
    override suspend fun idle(
        clock: Clock,
        until: Nanos,
        redial: Redial,
    ) = redials.idle(clock, until, redial, Watch.Off)

    override suspend fun idle(
        clock: Clock,
        until: Nanos,
        redial: Redial,
        watch: Watch,
    ) = redials.idle(clock, until, redial, watch)

    override fun toString(): String = "NetworkMonitor"
}
