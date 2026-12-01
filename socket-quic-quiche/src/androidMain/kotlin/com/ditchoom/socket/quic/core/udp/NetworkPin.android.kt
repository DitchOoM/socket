package com.ditchoom.socket.quic.core.udp

import android.net.Network
import java.io.IOException

/** Pins a channel's socket to [network] with `Network.bindSocket` before it binds; a refusal leaves it to be closed. */
internal fun pinTo(network: Network): PinHandle =
    PinHandle.Channel { channel ->
        try {
            network.bindSocket(channel.socket())
            Pinning.Pinned
        } catch (refused: IOException) {
            Pinning.Refused(Thrown(refused))
        }
    }

/** [network]'s handle, which `qnet` pins a socket to with `android_setsocknetwork` before it binds and connects. */
internal fun handleOf(network: Network): PinHandle = PinHandle.NetworkHandle(network.networkHandle)
