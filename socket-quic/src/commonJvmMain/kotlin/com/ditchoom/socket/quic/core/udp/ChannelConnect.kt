package com.ditchoom.socket.quic.core.udp

import java.io.IOException
import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel

/** What connecting a channel to its peer did. */
internal sealed interface ChannelConnect {
    data object Connected : ChannelConnect

    /** The platform refused it with [thrown]: no route to the peer from the channel's network, say. */
    class Refused(
        val thrown: IOException,
    ) : ChannelConnect
}

/** Connects [channel] to [peer], answering a refusal instead of throwing it. */
internal fun connectChannel(
    channel: DatagramChannel,
    peer: InetSocketAddress,
): ChannelConnect =
    try {
        channel.connect(peer)
        ChannelConnect.Connected
    } catch (refused: IOException) {
        ChannelConnect.Refused(refused)
    }
