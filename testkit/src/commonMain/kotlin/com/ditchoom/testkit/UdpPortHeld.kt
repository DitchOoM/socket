package com.ditchoom.testkit

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.transport.TransportConfig
import com.ditchoom.udp.bindUdp

/**
 * Whether nothing on this host holds UDP [port]: asked by binding it on every address, which takes a moment, where a QUIC dial to a
 * port nobody holds waits out its whole handshake bound. Holding the port means a server may be there, so only the dial can say more.
 */
suspend fun nothingHoldsUdpPort(port: Int): Boolean =
    bindUdp(BindTo.anyAddress(Port(port)), config = TransportConfig.Default) { }.fold({ true }, { false })
