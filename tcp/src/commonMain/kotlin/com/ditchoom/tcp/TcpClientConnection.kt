package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.transport.InternalSocketApi

@SubclassOptInRequired(InternalSocketApi::class)
interface TcpClientConnection : TcpConnection {
    /**
     * Connects to [to]. The [TcpConfig] is injected once at
     * [TcpConnection.allocate] time, not here: this only performs the connect.
     */
    suspend fun open(to: Dial)
}
