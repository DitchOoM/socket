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

    /** The handle's form pins no socket of this kind; the socket is not used. */
    data object Unpinnable : Pinning
}

/**
 * The platform's handle on one network a socket can be pinned to, in the form the stack that opens the socket takes:
 * on the JVM and Android a pin of a JDK datagram channel or a network handle `qnet` pins with; on Apple an interface
 * type a Network.framework connection is required to use.
 */
internal expect sealed class PinHandle

/** The network a `qnet` socket is opened on. */
internal sealed interface NativeNetwork {
    /** The default route: the spec's network is 0. */
    data object Default : NativeNetwork

    /** The platform's network [handle] (Android's `Network.getNetworkHandle`), pinned before the socket binds. */
    class Pinned(
        val handle: Long,
    ) : NativeNetwork
}

/** What a [PinHandle] is to a `qnet` socket: a network it pins, or none. */
internal sealed interface NativePin {
    class Pins(
        val network: NativeNetwork.Pinned,
    ) : NativePin

    data object Unpinnable : NativePin
}

/** This handle as a `qnet` socket's network. */
internal expect fun PinHandle.nativePin(): NativePin
