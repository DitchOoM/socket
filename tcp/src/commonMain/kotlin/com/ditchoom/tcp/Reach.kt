@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig

/**
 * Where a connect and a bind get their sockets: the operating system ([Os], the default), or a test's [SocketNetwork]
 * ([Through]) such as `:testkit`'s `FakeNetwork`, whose sockets have peers in the same process. A `reach` parameter of
 * `connectTcp`, `bindTcp` and `TcpConnection.transport`.
 *
 * It is a seam for tests, not a way to bind a connection to one of the device's networks (that is not offered here): production
 * code leaves it at [Os]. It is public so an app's own code can take a `reach` and its tests can hand it `FakeNetwork`.
 */
sealed interface Reach {
    /** The operating system's sockets. */
    data object Os : Reach

    /** Sockets of [network], not the operating system's. */
    data class Through(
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
 * [config] as a connect or bind through [reach] tells its facts: a simulated network shows everything, a real one keeps what
 * [config] chose.
 */
@OptIn(ExperimentalSansIoApi::class)
internal fun disclosedThrough(
    reach: Reach,
    config: TransportConfig,
): TransportConfig =
    when (reach) {
        Reach.Os -> config
        is Reach.Through ->
            reach.network.disclosure(config.disclosure).let {
                if (it ==
                    config.disclosure
                ) {
                    config
                } else {
                    config.withDisclosure(it)
                }
            }
    }
