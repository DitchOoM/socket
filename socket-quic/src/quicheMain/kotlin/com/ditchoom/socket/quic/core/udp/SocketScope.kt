package com.ditchoom.socket.quic.core.udp

import com.ditchoom.socket.quic.PathKey

/**
 * Which datagrams a server's socket takes, as the kernel delivers them: the most specific socket on the port wins. A
 * socket is a route, never an identity: whatever its scope, what it reads goes to the one demux by connection id.
 */
internal sealed interface SocketScope {
    /** The listener bound to the wildcard address: what no more specific socket takes. */
    data object Wildcard : SocketScope

    /** Bound to one local [address]: a listener bound to an address, or a member a wildcard listener opened for one. */
    class Local(
        val address: PathKey,
    ) : SocketScope

    /** Bound to [local] and connected to [peer]: every datagram of that 4-tuple. */
    class Tuple(
        val local: PathKey,
        val peer: PathKey,
    ) : SocketScope
}
