package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.transport.InterfaceKind
import com.ditchoom.transport.NetworkBinding
import kotlinx.coroutines.flow.emptyFlow

/**
 * Network.framework requires a connection to use an interface of either radio's type
 * (`nw_parameters_set_required_interface_type`): nothing is requested or held, so there is nothing to let go and no
 * state to follow. A radio with no interface leaves the connection unsatisfied, which its connect answers as no path; one
 * the user turned off for this app is answered as the access it withholds; a connection whose interface goes away fails
 * on its own.
 */
internal actual val radioSourceOfThisRuntime: RadioSource =
    RadioSource.Pinnable(setOf(NetworkKind.Wifi, NetworkKind.Cellular)) { radio ->
        RadioRequest(
            answer = { RadioAnswer.Attached(SocketPin.Network(NetworkId.KindOnly(radio), interfaceOf(radio)), emptyFlow()) },
            release = {},
        )
    }

/** The pin that requires [radio]'s interface type. */
internal fun interfaceOf(radio: NetworkKind.Radio): NetworkBinding =
    when (radio) {
        NetworkKind.Wifi -> NetworkBinding.Kind(InterfaceKind.Wifi)
        NetworkKind.Cellular -> NetworkBinding.Kind(InterfaceKind.Cellular)
    }
