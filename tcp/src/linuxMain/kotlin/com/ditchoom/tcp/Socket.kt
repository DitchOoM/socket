package com.ditchoom.tcp

import com.ditchoom.transport.NetworkBinding

/** TCP runs on the owned loops, over epoll, TLS too. */
internal actual fun TcpConnection.Companion.allocate(
    config: TcpConfig,
    binding: NetworkBinding,
): TcpClientConnection = EpollTcpClientConnection(config, binding)

internal actual fun PlatformTcpListener.Companion.allocate(config: TcpConfig): PlatformTcpListener = EpollTcpListener(config)
