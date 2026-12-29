package com.ditchoom.tcp

import com.ditchoom.tcp.internal.seat.SeatTcpClientConnection
import com.ditchoom.tcp.nio.SelectorTcpListener
import com.ditchoom.transport.NetworkBinding

// The JVM and Android transport is the owned selector loops (`internal/seat`) on every OS: clients and servers.
internal actual fun TcpConnection.Companion.allocate(
    config: TcpConfig,
    binding: NetworkBinding,
): TcpClientConnection = SeatTcpClientConnection(config, binding)

internal actual fun PlatformTcpListener.Companion.allocate(config: TcpConfig): PlatformTcpListener = SelectorTcpListener(config)
