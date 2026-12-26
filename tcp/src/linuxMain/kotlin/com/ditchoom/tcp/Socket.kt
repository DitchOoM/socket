package com.ditchoom.tcp

/** TCP runs on the owned loops, over epoll, TLS too. */
internal actual fun TcpConnection.Companion.allocate(config: TcpConfig): TcpClientConnection = EpollTcpClientConnection(config)

internal actual fun PlatformTcpListener.Companion.allocate(config: TcpConfig): PlatformTcpListener = EpollTcpListener(config)
