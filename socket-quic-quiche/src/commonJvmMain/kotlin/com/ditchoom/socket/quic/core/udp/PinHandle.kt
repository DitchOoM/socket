package com.ditchoom.socket.quic.core.udp

import java.nio.channels.DatagramChannel

/** Pins an unbound JDK datagram channel to one network: on Android `Network.bindSocket` on the channel's socket. */
internal actual class PinHandle(
    private val pin: (DatagramChannel) -> Pinning,
) {
    fun pin(channel: DatagramChannel): Pinning = pin.invoke(channel)
}
