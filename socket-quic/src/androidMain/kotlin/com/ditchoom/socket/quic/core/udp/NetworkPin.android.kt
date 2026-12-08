package com.ditchoom.socket.quic.core.udp

import android.net.Network

/** [network]'s handle, which `qnet` pins a socket to with `android_setsocknetwork` before it binds and connects. */
internal fun handleOf(network: Network): PinHandle = PinHandle.NetworkHandle(network.networkHandle)
