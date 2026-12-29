@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.notPut

/**
 * Allocates the platform client socket over [config], which holds for the connection's whole life; [TcpClientConnection.open] only performs the
 * connect. Each socket the open makes is put on the network [binding] names before it connects, or the open fails with [notPut]: an engine that
 * cannot put one there never opens it on another.
 */
internal expect fun TcpConnection.Companion.allocate(
    config: TcpConfig,
    binding: NetworkBinding,
): TcpClientConnection
