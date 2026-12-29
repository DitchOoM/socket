package com.ditchoom.tcp

import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportConfig

/** A client socket the system routes. */
internal fun TcpConnection.Companion.allocate(config: TcpConfig = TcpConfig.Default): TcpClientConnection =
    allocate(config, NetworkBinding.DefaultRoute)

/** [allocate] for a plain (no TLS, default options) client over [config]. */
internal fun TcpConnection.Companion.allocate(config: TransportConfig): TcpClientConnection = allocate(TcpConfig.client(config))
