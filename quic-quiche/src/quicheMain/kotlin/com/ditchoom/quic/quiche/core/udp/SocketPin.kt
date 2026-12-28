package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.network.NetworkId
import com.ditchoom.transport.NetworkBinding

/** Where a socket the loop opens routes: by the default route, or pinned to one network whatever the default is. */
internal sealed interface SocketPin {
    /** The platform's default route carries it. */
    data object Default : SocketPin

    /** Network [id] carries it, as [binding] puts a socket on it, whatever the default route is. */
    class Network(
        val id: NetworkId,
        val binding: NetworkBinding,
    ) : SocketPin
}
