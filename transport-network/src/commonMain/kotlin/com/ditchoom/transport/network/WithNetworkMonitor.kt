@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.shared
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Watch
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.RedialHints
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException

/**
 * This configuration with [network] as the monitor its connections hear the network from.
 *
 * A QUIC connection watches it for as long as it lives: to move to another network (`MigrationPolicy.Automatic`), and to say what the
 * network was doing when it ended. Without this call it watches the process-shared monitor; to watch none, pass
 * [NetworkMonitor.AlwaysAvailable].
 *
 * A session hears it while it waits to dial again: the network worth trying or another
 * network means dial now (paced; see `Reconnect.withHintPace`), no network means the slow offline pace. A one-off
 * `connect` over TCP never reads it: it always dials and answers by its own timeout, since a monitor can be late or wrong.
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
    withRedialHints(NetworkHints(NetworkRedial(network), network))

/**
 * The monitor [withNetworkMonitor] gave this configuration, asked for now, or the process-shared one when it gave none; the caller's or the
 * process's to close, never a connection's. One that cannot be had is [NetworkMonitor.AlwaysAvailable], as for a session's redials.
 */
@InternalSocketApi
public suspend fun TransportConfig.networkMonitor(): NetworkMonitor =
    when (val hints = redialHints) {
        is NetworkHints ->
            try {
                hints.network()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                NetworkMonitor.AlwaysAvailable
            }
        else -> NetworkMonitor.shared()
    }

private class NetworkHints(
    private val redials: NetworkRedial,
    val network: suspend () -> NetworkMonitor,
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
