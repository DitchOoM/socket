package com.ditchoom.tcp

import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportException

internal actual fun TcpConnection.Companion.allocate(
    config: TcpConfig,
    binding: NetworkBinding,
): TcpClientConnection = throw TransportException(IoFault.NoSockets)

internal actual fun PlatformTcpListener.Companion.allocate(config: TcpConfig): PlatformTcpListener =
    throw TransportException(IoFault.NoSockets)
