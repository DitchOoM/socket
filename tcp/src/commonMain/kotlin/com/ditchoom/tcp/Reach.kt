@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig

/**
 * Where a connect and a bind get their sockets: the operating system ([Os]), or a test's [SocketNetwork] ([Through]) such as
 * `:testkit`'s `FakeNetwork`. The public verbs always use [Os]; `:testkit` reaches the others.
 */
@InternalSocketApi
sealed interface Reach {
    /** The operating system's sockets. */
    data object Os : Reach

    /** Sockets of [network], not the operating system's. */
    @Value
    class Through(
        val network: SocketNetwork,
    ) : Reach
}

/** The client socket this connect opens: the operating system's, or [reach]'s network's. */
internal fun TcpConfig.allocateClient(reach: Reach): TcpClientConnection =
    when (reach) {
        Reach.Os -> TcpConnection.allocate(this)
        is Reach.Through -> reach.network.allocateClient(this)
    }

/** The server socket this bind opens: the operating system's, or [reach]'s network's. */
internal fun TcpConfig.allocateServer(reach: Reach): PlatformTcpListener =
    when (reach) {
        Reach.Os -> PlatformTcpListener.allocate(this)
        is Reach.Through -> reach.network.allocateServer(this)
    }

/**
 * [config] as a connect or bind through [reach] tells its facts and keeps its time: a simulated network shows everything and
 * gives its clocks and its dispatcher, a real one keeps what [config] chose.
 */
@OptIn(ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)
internal fun disclosedThrough(
    reach: Reach,
    config: TransportConfig,
): TransportConfig =
    when (reach) {
        Reach.Os -> config
        is Reach.Through -> {
            val shown = reach.network.disclosure(config.disclosure)
            val disclosed = if (shown == config.disclosure) config else config.withDisclosure(shown)
            when (val time = reach.network.time()) {
                NetworkTime.Process -> disclosed
                is NetworkTime.Simulated -> disclosed.withClocks(time.clocks).withEndWork(time.dispatcher)
            }
        }
    }
