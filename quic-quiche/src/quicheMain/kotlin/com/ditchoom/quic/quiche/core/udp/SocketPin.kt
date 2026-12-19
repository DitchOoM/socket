package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.network.NetworkId
import com.ditchoom.transport.NetworkBinding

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

/**
 * The platform's handle on one network a socket can be pinned to, in the form the stack that opens the socket takes:
 * on the JVM and Android a network handle `qnet` pins with; on Apple an interface type a Network.framework connection is
 * required to use.
 */
internal expect sealed class PinHandle

/** What a [PinHandle] is to a datagram engine: the binding that puts a socket on its network, or none. */
internal sealed interface PinBinding {
    data class Binds(
        val binding: NetworkBinding,
    ) : PinBinding

    data object Unpinnable : PinBinding
}

/** This handle as the binding a socket opened on its network is asked for. */
internal expect fun PinHandle.binding(): PinBinding
