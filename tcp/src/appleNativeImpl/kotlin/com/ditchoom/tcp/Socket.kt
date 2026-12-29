package com.ditchoom.tcp

import com.ditchoom.transport.NetworkBinding

/**
 * Allocates a client socket using Apple's Network.framework.
 *
 * Supports zero-copy data transfer with native NSData buffers.
 */
internal actual fun TcpConnection.Companion.allocate(
    config: TcpConfig,
    binding: NetworkBinding,
): TcpClientConnection = NWTcpConnection(config, binding)

/**
 * Allocates a server socket using Apple's Network.framework.
 *
 * Returns zero-copy socket wrappers for accepted connections.
 */
internal actual fun PlatformTcpListener.Companion.allocate(config: TcpConfig): PlatformTcpListener = NWTcpListener(config)
