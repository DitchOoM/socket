package com.ditchoom.transport

interface TcpClientConnection : TcpConnection {
    /**
     * Connects to [hostname]:[port]. The [TransportConfig] is injected once at
     * [TcpConnection.allocate] time, not here — this only performs the connect.
     */
    suspend fun open(
        port: Int,
        hostname: String? = null,
    )
}
