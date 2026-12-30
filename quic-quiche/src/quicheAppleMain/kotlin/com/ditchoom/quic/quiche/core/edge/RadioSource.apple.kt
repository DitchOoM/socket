package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.InterfaceKind
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.transport.NetworkPin
import kotlinx.coroutines.flow.flowOf

/**
 * Network.framework requires a connection to use an interface of either radio's type
 * (`nw_parameters_set_required_interface_type`): nothing is requested or held, so there is nothing to let go and no
 * change to follow. A radio with no interface leaves the connection unsatisfied, which its connect answers as no path; one
 * the user turned off for this app is answered as the access it withholds; a connection whose interface goes away fails
 * on its own.
 */
internal actual val radioSourceOfThisRuntime: RadioSource =
    RadioSource.Pinnable(setOf(NetworkKind.Wifi, NetworkKind.Cellular)) { radio ->
        RadioRequest(
            answer = {
                val pin = SocketPin.Network(NetworkId.KindOnly(radio), interfaceOf(radio))
                RadioAnswer.Attached(pin, flowOf(RadioNow.Attached(pin)))
            },
            release = {},
        )
    }

/** The pin that requires [radio]'s interface type. */
internal fun interfaceOf(radio: NetworkKind.Radio): NetworkPin =
    when (radio) {
        NetworkKind.Wifi -> NetworkPin.Kind(InterfaceKind.Wifi)
        NetworkKind.Cellular -> NetworkPin.Kind(InterfaceKind.Cellular)
    }
