@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.ClientSocket
import com.ditchoom.transport.ClientToServerSocket
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.SocketNetwork
import com.ditchoom.transport.TransportConfig

/** The client socket this configuration's connect opens: the operating system's, or its [SocketNetwork]'s. */
internal fun TransportConfig.allocateClient(): ClientToServerSocket =
    when (val r = reach) {
        TransportConfig.Reach.Os -> ClientSocket.allocate(this)
        is TransportConfig.Reach.Through -> r.network.allocateClient(this)
    }

/** The server socket this configuration's bind opens: the operating system's, or its [SocketNetwork]'s. */
internal fun TransportConfig.allocateServer(): ServerSocket =
    when (val r = reach) {
        TransportConfig.Reach.Os -> ServerSocket.allocate(this)
        is TransportConfig.Reach.Through -> r.network.allocateServer(this)
    }
