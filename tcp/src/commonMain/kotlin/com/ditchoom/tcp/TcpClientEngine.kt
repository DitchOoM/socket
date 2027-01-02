package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.transport.InternalSocketApi

/**
 * An engine that dials: made over its config, not connected; [open] connects it. What [open] opened becomes a [TcpConnection]
 * (the app never holds one that is not open yet).
 */
@InternalSocketApi
@SubclassOptInRequired(InternalSocketApi::class)
interface TcpClientEngine : TcpEngine {
    /**
     * Connects to [to]. The [TcpConfig] is injected once at
     * [TcpConnection.allocate] time, not here: this only performs the connect.
     */
    suspend fun open(to: Dial)
}
