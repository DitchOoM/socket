package com.ditchoom.udp

import com.ditchoom.address.SocketAddress

/**
 * A [SocketAddress] of this module's own that can name port 0, the system-picked port of a bind request, which is no
 * [com.ditchoom.address.Port]. Reading [SocketAddress.port] on one of those throws; [portNumber] never does.
 */
@InternalDatagramLoopApi
public interface PortNumbered {
    /** The port as a sockaddr holds it: 0 for the ephemeral port of a bind request. */
    public val portNumber: Int
}

/** The port of [this] as a number: 0 for a bind request on the ephemeral port, the port otherwise. */
@InternalDatagramLoopApi
public fun SocketAddress.portNumber(): Int =
    when (this) {
        is PortNumbered -> portNumber
        else -> port.number
    }
