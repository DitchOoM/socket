@file:OptIn(InternalSocketApi::class)

package com.ditchoom.socket.tcp

import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ClientToServerSocket
import com.ditchoom.socket.InternalSocketApi
import com.ditchoom.socket.ServerSocket
import com.ditchoom.socket.SocketNetwork
import com.ditchoom.socket.TransportConfig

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
