@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.socket.network

import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.shared
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Transport

/**
 * This transport, hearing the network while its session waits to dial again: the network worth trying or another network
 * means dial now (paced; see `Reconnect.withHintPace`), no network means the slow offline pace. The monitor starts at the
 * first wait, not before, and the default is the process-shared one, which nothing here closes. [network] chooses another (a
 * test's); one that cannot be had (Android without `ACCESS_NETWORK_STATE`, say) or [NetworkMonitor.AlwaysAvailable] means
 * the plain backoff, never an error. Everything else is [this] transport's own.
 *
 * ```
 * val transport = ClientSocket.transport(1883, "broker.example.com", TransportConfig()).withNetworkMonitor()
 * ```
 */
@ExperimentalSansIoApi
public fun Transport.withNetworkMonitor(network: suspend () -> NetworkMonitor = { NetworkMonitor.shared() }): Transport =
    NetworkAwareTransport(this, NetworkRedial(network))

private class NetworkAwareTransport(
    private val inner: Transport,
    private val redials: NetworkRedial,
) : Transport {
    override val clock: Clock get() = inner.clock

    override suspend fun run(session: Driven): Failure = inner.run(session)

    override suspend fun idle(
        until: Nanos,
        redial: Redial,
    ): Unit = redials.idle(clock, until, redial)

    override fun toString(): String = "$inner+NetworkMonitor"
}
