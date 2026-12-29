package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.network.NetworkId
import com.ditchoom.transport.NetworkPin

/** Where a socket the loop opens routes: by the default route, or pinned to one network whatever the default is. */
internal sealed interface SocketPin {
    /** The platform's default route carries it. */
    data object Default : SocketPin

    /** Network [id] carries it, which [pin] names to a socket, whatever the default route is: if it may be there as the socket is opened. */
    class Network(
        val id: NetworkId,
        val pin: NetworkPin,
    ) : SocketPin
}
