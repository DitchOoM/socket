package com.ditchoom.socket.quic.core.udp

/** A network as Kotlin/Native pins a socket to it. */
internal actual sealed class PinHandle {
    /** Network.framework: a connection required to use a cellular interface, whichever one the device has. */
    data object CellularInterface : PinHandle()

    /** Network.framework: a connection required to use a Wi-Fi interface, whichever one the device has. */
    data object WifiInterface : PinHandle()
}

/** No `qnet` socket is pinned on Kotlin/Native: Apple pins its Network.framework connections instead. */
internal actual fun PinHandle.nativePin(): NativePin =
    when (this) {
        is PinHandle.CellularInterface, is PinHandle.WifiInterface -> NativePin.Unpinnable
    }
