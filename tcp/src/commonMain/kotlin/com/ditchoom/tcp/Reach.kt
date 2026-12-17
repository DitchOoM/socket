@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SocketNetwork
import com.ditchoom.transport.TcpClientConnection
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TcpListener
import com.ditchoom.transport.TransportConfig

/** The client socket this configuration's connect opens: the operating system's, or its [SocketNetwork]'s. */
internal fun TransportConfig.allocateClient(): TcpClientConnection =
    when (val r = reach) {
        TransportConfig.Reach.Os -> TcpConnection.allocate(this)
        is TransportConfig.Reach.Through -> r.network.allocateClient(this)
    }

/** The server socket this configuration's bind opens: the operating system's, or its [SocketNetwork]'s. */
internal fun TransportConfig.allocateServer(): TcpListener =
    when (val r = reach) {
        TransportConfig.Reach.Os -> TcpListener.allocate(this)
        is TransportConfig.Reach.Through -> r.network.allocateServer(this)
    }
