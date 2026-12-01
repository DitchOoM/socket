package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.core.udp.PinHandle
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind

/**
 * Network.framework requires a connection to use an interface of either radio's type
 * (`nw_parameters_set_required_interface_type`): nothing is requested or held, and a radio with no interface leaves the
 * connection unsatisfied, which its connect answers as no path.
 */
internal actual val radioSourceOfThisRuntime: RadioSource =
    RadioSource.Pinnable(setOf(NetworkKind.Wifi, NetworkKind.Cellular)) { radio, _ ->
        RadioTaken.Attached(SocketPin.Network(NetworkId.KindOnly(radio), interfaceOf(radio))) {}
    }

private fun interfaceOf(radio: NetworkKind.Radio): PinHandle =
    when (radio) {
        NetworkKind.Wifi -> PinHandle.WifiInterface
        NetworkKind.Cellular -> PinHandle.CellularInterface
    }
