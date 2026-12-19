package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.transport.TransportConfig

interface TcpClientConnection : TcpConnection {
    /**
     * Connects to [to]. The [TransportConfig] is injected once at
     * [TcpConnection.allocate] time, not here: this only performs the connect.
     */
    suspend fun open(to: Dial)
}
