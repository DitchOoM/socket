package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.transport.NetworkBinding

/** A network as the JVM and Android pin a socket to it. */
internal actual sealed class PinHandle {
    /** A network's handle (Android's `Network.getNetworkHandle`), which `qnet` pins a socket to before it binds. */
    class NetworkHandle(
        val handle: Long,
    ) : PinHandle()
}

internal actual fun PinHandle.binding(): PinBinding =
    when (this) {
        is PinHandle.NetworkHandle -> PinBinding.Binds(NetworkBinding.Handle(handle))
    }
