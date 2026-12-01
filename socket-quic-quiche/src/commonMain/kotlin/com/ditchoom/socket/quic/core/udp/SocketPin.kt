package com.ditchoom.socket.quic.core.udp

import com.ditchoom.socket.transport.NetworkId

/** Where a socket the loop opens routes: by the default route, or pinned to one network whatever the default is. */
internal sealed interface SocketPin {
    /** The platform's default route carries it. */
    data object Default : SocketPin

    /** Network [id] carries it, through the platform's [handle] on that network, whatever the default route is. */
    class Network(
        val id: NetworkId,
        val handle: PinHandle,
    ) : SocketPin
}

/** What pinning a socket did, before it is bound. */
internal sealed interface Pinning {
    data object Pinned : Pinning

    /** The platform refused it; the socket is not used. */
    class Refused(
        val thrown: Thrown,
    ) : Pinning
}

/**
 * The platform's handle on one network a socket can be pinned to: on the JVM and Android a pin of a JDK datagram
 * channel (Android's `Network.bindSocket`); on Kotlin/Native no value exists, as no native socket is pinned yet.
 */
internal expect class PinHandle
