package com.ditchoom.socket.quic.core.udp

import java.nio.channels.DatagramChannel

/** A network as the JDK stack and the native stack each pin a socket to it. */
internal actual sealed class PinHandle {
    /** Pins an unbound JDK datagram channel: on Android `Network.bindSocket` on the channel's socket. */
    class Channel(
        private val pin: (DatagramChannel) -> Pinning,
    ) : PinHandle() {
        fun pin(channel: DatagramChannel): Pinning = pin.invoke(channel)
    }

    /** A network's handle (Android's `Network.getNetworkHandle`), which `qnet` pins a socket to before it binds. */
    class NetworkHandle(
        val handle: Long,
    ) : PinHandle()
}

internal actual fun PinHandle.nativePin(): NativePin =
    when (this) {
        is PinHandle.Channel -> NativePin.Unpinnable
        is PinHandle.NetworkHandle -> NativePin.Pins(NativeNetwork.Pinned(handle))
    }
