package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.io.datagram.PeerKey

/** Where a socket sends: one peer it is connected to, or any address a datagram names. */
internal sealed interface SocketPeer {
    class Connected(
        val peer: PeerKey,
    ) : SocketPeer

    data object Unconnected : SocketPeer
}
