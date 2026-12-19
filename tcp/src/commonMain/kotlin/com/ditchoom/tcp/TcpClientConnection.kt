package com.ditchoom.tcp

import com.ditchoom.address.Dial

interface TcpClientConnection : TcpConnection {
    /**
     * Connects to [to]. The [TcpConfig] is injected once at
     * [TcpConnection.allocate] time, not here: this only performs the connect.
     */
    suspend fun open(to: Dial)
}
