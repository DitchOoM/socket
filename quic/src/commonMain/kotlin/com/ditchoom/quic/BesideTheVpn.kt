package com.ditchoom.quic

/** A connection that knows whether a VPN came up beside the network it is on ([com.ditchoom.transport.RunsBesideVpn]). */
@InternalQuicApi
interface BesideTheVpn {
    /** Whether it lies beside one it may not go around now: what runs goes on, and nothing new belongs on it until it moved in there. Any thread. */
    fun isBesideVpn(): Boolean
}
