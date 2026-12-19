package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.transport.InterfaceKind
import com.ditchoom.transport.NetworkBinding

/** A network as Kotlin/Native pins a socket to it. */
internal actual sealed class PinHandle {
    /** Network.framework: a connection required to use a cellular interface, whichever one the device has. */
    data object CellularInterface : PinHandle()

    /** Network.framework: a connection required to use a Wi-Fi interface, whichever one the device has. */
    data object WifiInterface : PinHandle()
}

internal actual fun PinHandle.binding(): PinBinding =
    when (this) {
        is PinHandle.CellularInterface -> PinBinding.Binds(NetworkBinding.Kind(InterfaceKind.Cellular))
        is PinHandle.WifiInterface -> PinBinding.Binds(NetworkBinding.Kind(InterfaceKind.Wifi))
    }
