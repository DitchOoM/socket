package com.ditchoom.socket.quic.core.udp

import android.net.Network
import java.io.IOException

/** Pins a channel's socket to [network] with `Network.bindSocket` before it binds; a refusal leaves it to be closed. */
internal fun pinTo(network: Network): PinHandle =
    PinHandle { channel ->
        try {
            network.bindSocket(channel.socket())
            Pinning.Pinned
        } catch (refused: IOException) {
            Pinning.Refused(Thrown(refused))
        }
    }
